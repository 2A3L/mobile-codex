package dev.mobilecodex.app;

import android.content.Context;
import androidx.core.content.FileProvider;

public final class WorkspaceFileProvider extends FileProvider {
    static String authority(Context context) {
        return context.getPackageName() + ".workspacefiles";
    }
}
