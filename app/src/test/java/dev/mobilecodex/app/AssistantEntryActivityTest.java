package dev.mobilecodex.app;

import android.app.Application;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 29, application = Application.class)
public class AssistantEntryActivityTest {
    @Test public void systemAssistAndLauncherResolveToSeparateTasks() {
        Application app = RuntimeEnvironment.getApplication();
        PackageManager packages = app.getPackageManager();
        Intent assist = new Intent(Intent.ACTION_ASSIST).setPackage(app.getPackageName());
        ActivityInfo shortcut = packages.resolveActivity(assist, PackageManager.MATCH_DEFAULT_ONLY).activityInfo;
        assertEquals(AssistantEntryActivity.class.getName(), shortcut.name);
        assertEquals("android.permission.STATUS_BAR_SERVICE", shortcut.permission);
        assertNull(shortcut.taskAffinity);

        Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(app.getPackageName());
        assertEquals(MainActivity.class.getName(), packages.resolveActivity(launch, 0).activityInfo.name);
    }

    @Test public void ignoresUnexpectedAction() {
        AssistantEntryActivity shortcut = Robolectric.buildActivity(AssistantEntryActivity.class,
            new Intent(Intent.ACTION_VIEW)).create().get();
        assertTrue(shortcut.isFinishing());
    }
}
