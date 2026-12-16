package io.github.weiwus.dshmobile;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** 下载新版 APK 并调起系统安装器。 */
public final class Updater {

    private Updater() {
    }

    public static File target(Context context) {
        return new File(context.getCacheDir(), "dsh-mobile-update.apk");
    }

    /** 下载到缓存目录；只有下载完整才返回文件。 */
    public static File download(Context context, UpdateChecker.Release release) throws IOException {
        if (release == null || release.apkUrl.isEmpty()) {
            throw new IOException("这个版本没有可下载的 APK");
        }
        File target = target(context);
        File temp = new File(target.getAbsolutePath() + ".part");
        Request request = new Request.Builder()
                .url(release.apkUrl)
                .header("User-Agent", "dsh-mobile")
                .build();
        try (Response response = UpdateChecker.client().newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("下载失败（HTTP " + response.code() + "）");
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("下载内容为空");
            }
            try (InputStream in = body.byteStream(); FileOutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            }
        }
        if (target.exists() && !target.delete()) {
            throw new IOException("无法替换旧的安装包");
        }
        if (!temp.renameTo(target)) {
            throw new IOException("无法保存安装包");
        }
        return target;
    }

    /** 调起系统安装器；需要用户允许“安装未知应用”。 */
    public static void install(Activity activity, File apk) {
        Uri uri = FileProvider.getUriForFile(
                activity, activity.getPackageName() + ".fileprovider", apk);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        activity.startActivity(intent);
    }
}
