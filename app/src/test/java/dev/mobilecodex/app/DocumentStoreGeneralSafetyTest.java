package dev.mobilecodex.app;

import android.app.Application;
import android.content.Context;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static dev.mobilecodex.app.core.Json.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class DocumentStoreGeneralSafetyTest {
    private Context context;
    private File fixture;
    private File outside;
    private static final String ROOT = "general-safety-fixture";

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("projects", 0).edit().clear().commit();
        context.getSharedPreferences("workspace", 0).edit().clear().commit();
        fixture = new File(new File(context.getFilesDir(), "workspace"), ROOT);
        delete(fixture); assertTrue(fixture.mkdirs());
    }
    @After public void cleanup() throws Exception { delete(fixture); if (outside != null) Files.deleteIfExists(outside.toPath()); }

    private DocumentStore store() { return new DocumentStore(context); }
    private String path(String child) { return ROOT + "/" + child; }
    private static void delete(File value) throws Exception {
        if (!value.exists() && !Files.isSymbolicLink(value.toPath())) return;
        if (!Files.isSymbolicLink(value.toPath()) && value.isDirectory()) {
            File[] children = value.listFiles(); if (children != null) for (File child : children) delete(child);
        }
        Files.deleteIfExists(value.toPath());
    }

    @Test public void rejectsAbsoluteTraversalAndGeneralRootMutation() throws Exception {
        DocumentStore store = store();
        assertThrows(Exception.class, () -> store.read("../outside.txt"));
        assertThrows(Exception.class, () -> store.read("/outside.txt"));
        assertThrows(IOException.class, () -> store.prepare("mobile_delete", obj("path", "")));
        assertTrue(fixture.isDirectory());
    }

    @Test public void viewerResolvesOnlyOneRegularWorkspaceFile() throws Exception {
        var bytes = "Exact workspace bytes".getBytes(StandardCharsets.UTF_8);
        File file = new File(fixture, "result.txt");
        Files.write(file.toPath(), bytes);
        outside = new File(context.getCacheDir(), "viewer-outside.txt");
        Files.write(outside.toPath(), new byte[]{42});
        Files.createSymbolicLink(new File(fixture, "escape.txt").toPath(), outside.toPath());

        DocumentStore store = store();
        var uri = store.workspaceFileUri(path("result.txt"));
        assertEquals("content", uri.getScheme());
        assertEquals(WorkspaceFileProvider.authority(context), uri.getAuthority());
        try (var stream = context.getContentResolver().openInputStream(uri)) {
            assertNotNull(stream);
            assertArrayEquals(bytes, stream.readAllBytes());
        }
        assertThrows(IOException.class, () -> store.workspaceFileUri(""));
        assertThrows(IOException.class, () -> store.workspaceFileUri(ROOT));
        assertThrows(IOException.class, () -> store.workspaceFileUri(file.getAbsolutePath()));
        assertThrows(IOException.class, () -> store.workspaceFileUri(path("escape.txt")));
        assertThrows(IllegalArgumentException.class, () -> store.workspaceFileUri("../viewer-outside.txt"));
    }

    @Test public void sharedCopiesKeepExactBytesAndPublishOnlyCompleteFiles() throws Exception {
        DocumentStore store = store();
        byte[] original = {0, 1, (byte) 0xff};
        String first = store.saveSharedFile(new ByteArrayInputStream(original), "../../escape.txt", () -> false, () -> {});
        String second = store.saveSharedFile(new ByteArrayInputStream(new byte[]{42}), "../../escape.txt", () -> false, () -> {});
        assertNotEquals(first, second);
        assertTrue(first.matches("shared/[0-9a-f-]+/file-\\.\\._\\.\\._escape\\.txt"));
        File root = store.directDirectory();
        File firstFile = new File(root, first), secondFile = new File(root, second);
        try {
            assertArrayEquals(original, Files.readAllBytes(firstFile.toPath()));
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(secondFile.toPath()));
            File shared = new File(root, "shared");
            int before = shared.list().length;
            var cancel = new java.util.concurrent.atomic.AtomicBoolean();
            var source = new ByteArrayInputStream(original) {
                @Override public int read(byte[] bytes) throws IOException {
                    int count = super.read(bytes);
                    cancel.set(true);
                    return count;
                }
            };
            assertThrows(InterruptedIOException.class, () -> store.saveSharedFile(source, "partial.txt", cancel::get, () -> {}));
            assertThrows(IOException.class, () -> store.saveSharedFile(new ByteArrayInputStream(original), "revoked.txt", () -> false,
                () -> { throw new IOException("The read grant was revoked before publication"); }));
            assertEquals(before, shared.list().length);
            assertArrayEquals(original, Files.readAllBytes(firstFile.toPath()));
        } finally {
            delete(firstFile.getParentFile());
            delete(secondFile.getParentFile());
        }
    }

    @Test public void symlinkReadWriteAndRecursiveDeleteFailBeforeAnyLocalDeletion() throws Exception {
        outside = new File(context.getCacheDir(), "general-safety-outside.txt");
        Files.write(outside.toPath(), "outside".getBytes(StandardCharsets.UTF_8));
        File tree = new File(fixture, "tree"); assertTrue(tree.mkdir());
        File kept = new File(tree, "kept.txt"); Files.write(kept.toPath(), "keep".getBytes(StandardCharsets.UTF_8));
        Files.createSymbolicLink(new File(tree, "escape").toPath(), outside.toPath());
        DocumentStore store = store();
        assertThrows(IOException.class, () -> store.read(path("tree/escape")));
        assertThrows(IOException.class, () -> store.prepare("mobile_write", obj("path", path("tree/escape"), "content", "bad", "expectedSha256", "x")));
        assertThrows(IOException.class, () -> store.prepare("mobile_delete", obj("path", path("tree"))));
        // A link inserted while the user reviews a clean directory must also
        // fail at commit, before any sibling can be removed.
        Files.delete(new File(tree, "escape").toPath());
        DocumentStore.Mutation deletion = store.prepare("mobile_delete", obj("path", path("tree")));
        Files.createSymbolicLink(new File(tree, "escape").toPath(), outside.toPath());
        assertThrows(IOException.class, () -> store.commit(deletion));
        assertTrue("a nested symlink must abort before siblings are deleted", kept.isFile());
        assertTrue(tree.isDirectory()); assertEquals("outside", new String(Files.readAllBytes(outside.toPath()), StandardCharsets.UTF_8));
        Files.deleteIfExists(outside.toPath()); outside = null;
    }

    @Test public void staleWriteAndCreateOverwriteAreRejectedWithoutChangingBytes() throws Exception {
        File file = new File(fixture, "existing.txt"); Files.write(file.toPath(), "before".getBytes(StandardCharsets.UTF_8));
        DocumentStore store = store(); String item = path("existing.txt");
        assertThrows(IOException.class, () -> store.prepare("mobile_create", obj("path", item, "content", "replacement")));
        JSONObject read = store.read(item);
        DocumentStore.Mutation stale = store.prepare("mobile_write", obj("path", item, "content", "after", "expectedSha256", read.getString("sha256")));
        Files.write(file.toPath(), "external".getBytes(StandardCharsets.UTF_8));
        assertThrows(Exception.class, () -> store.commit(stale));
        assertEquals("external", new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }

    @Test public void recursiveDeletionRequiresFreshApprovalWhenADeepEntryAppears() throws Exception {
        File folder = new File(fixture, "reviewed");
        File nested = new File(folder, "deep");
        assertTrue(nested.mkdirs());
        var before = new File(nested, "before.bin").toPath();
        var added = new File(nested, "new.bin").toPath();
        byte[] original = {0x00, 0x31, (byte) 0xff};
        byte[] late = {0x24, 0x00, 0x7f};
        Files.write(before, original);
        DocumentStore store = store();
        JSONObject args = obj("path", path("reviewed"));
        var approval = store.prepare("mobile_delete", args);
        var folderTime = Files.getLastModifiedTime(folder.toPath());

        Files.write(added, late);
        assertEquals(folderTime, Files.getLastModifiedTime(folder.toPath()));
        assertThrows(IOException.class, () -> store.commit(approval));
        assertArrayEquals(original, Files.readAllBytes(before));
        assertArrayEquals(late, Files.readAllBytes(added));

        assertTrue(store.commit(store.prepare("mobile_delete", args)).getBoolean("ok"));
        assertFalse(folder.exists());
    }

    @Test public void smallWriteAndDeleteRecoveryRestoreOriginalBytes() throws Exception {
        File file = new File(fixture, "recover.txt"); Files.write(file.toPath(), "before".getBytes(StandardCharsets.UTF_8));
        DocumentStore store = store(); String item = path("recover.txt");
        JSONObject read = store.read(item);
        String writeRecovery = store.commit(store.prepare("mobile_write", obj("path", item, "content", "after", "expectedSha256", read.getString("sha256")))).getString("recoveryId");
        JSONObject preview = store.previewRecovery(writeRecovery); assertTrue(preview.getBoolean("canRestore"));
        JSONObject restore = store.recoveryMutation(writeRecovery);
        store.commit(store.prepare(restore.getString("operation"), restore.getJSONObject("arguments")));
        assertEquals("before", store.read(item).getString("content"));

        String deleteRecovery = store.commit(store.prepare("mobile_delete", obj("path", item))).getString("recoveryId");
        assertFalse(file.exists()); assertTrue(store.previewRecovery(deleteRecovery).getBoolean("canRestore"));
        restore = store.recoveryMutation(deleteRecovery);
        store.commit(store.prepare(restore.getString("operation"), restore.getJSONObject("arguments")));
        assertArrayEquals("before".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(file.toPath()));
    }

    @Test public void mkdirListSearchRenameAndMovePreserveContent() throws Exception {
        DocumentStore store = store(); String folder = path("folder"), destination = path("destination");
        store.commit(store.prepare("mobile_mkdir", obj("path", folder)));
        store.commit(store.prepare("mobile_mkdir", obj("path", destination)));
        store.commit(store.prepare("mobile_create", obj("path", folder + "/alpha.txt", "content", "payload")));
        JSONArray listed = store.list(folder).getJSONArray("entries"); assertEquals("alpha.txt", listed.getJSONObject(0).getString("name"));
        assertEquals("alpha.txt", store.search("alpha").getJSONArray("entries").getJSONObject(0).getString("name"));
        store.commit(store.prepare("mobile_rename", obj("path", folder + "/alpha.txt", "name", "beta.txt")));
        store.commit(store.prepare("mobile_move", obj("path", folder + "/beta.txt", "destination", destination)));
        assertEquals("payload", store.read(destination + "/beta.txt").getString("content"));
    }
}
