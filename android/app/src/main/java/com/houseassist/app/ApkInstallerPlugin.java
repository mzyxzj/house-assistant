package com.houseassist.app;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.FileProvider;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 应用内升级：从固定地址下载 APK 到缓存目录，校验后交给系统安装器。
 * 不做静默安装——安卓不允许，最终确认框始终由系统弹出。
 */
@CapacitorPlugin(name = "ApkInstaller")
public class ApkInstallerPlugin extends Plugin {

    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    /** 下载并安装。url 必须是 https 的 .apk 直链。 */
    @PluginMethod
    public void downloadAndInstall(final PluginCall call) {
        final String url = call.getString("url");
        if (url == null || url.trim().isEmpty()) {
            call.reject("缺少下载地址");
            return;
        }
        if (!url.startsWith("https://")) {
            call.reject("只允许 https 下载");
            return;
        }

        pool.execute(() -> {
            File out = new File(getContext().getCacheDir(), "update.apk");
            HttpURLConnection conn = null;
            try {
                if (out.exists() && !out.delete()) {
                    // 删不掉就换个名字，避免写进旧文件
                    out = new File(getContext().getCacheDir(), "update-" + System.currentTimeMillis() + ".apk");
                }

                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(60000);
                conn.setRequestProperty("User-Agent", "HouseAssist-App");
                conn.setRequestProperty("Accept", "application/octet-stream");

                int code = conn.getResponseCode();
                if (code != HttpURLConnection.HTTP_OK) {
                    call.reject("下载失败，服务器返回 " + code);
                    return;
                }

                long total = conn.getContentLengthLong();
                long done = 0;
                int lastPct = -1;
                byte[] buf = new byte[16 * 1024];

                try (InputStream in = conn.getInputStream();
                     FileOutputStream fos = new FileOutputStream(out)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        done += n;
                        if (total > 0) {
                            int pct = (int) (done * 100 / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                JSObject p = new JSObject();
                                p.put("percent", pct);
                                p.put("received", done);
                                p.put("total", total);
                                notifyListeners("downloadProgress", p);
                            }
                        }
                    }
                }

                // 校验：太小或不是 zip（PK 头）就认为下载到的是错误页
                if (out.length() < 300 * 1024) {
                    call.reject("下载的文件不完整（" + out.length() + " 字节）");
                    return;
                }
                if (!looksLikeApk(out)) {
                    call.reject("下载到的不是安装包，可能被网络拦截了");
                    return;
                }

                launchInstaller(out, call);

            } catch (Exception e) {
                call.reject("下载失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    /** 只安装已下载好的文件（备用入口）。 */
    @PluginMethod
    public void install(PluginCall call) {
        String path = call.getString("path");
        if (path == null) {
            call.reject("缺少文件路径");
            return;
        }
        File f = new File(path);
        if (!f.exists()) {
            call.reject("文件不存在");
            return;
        }
        launchInstaller(f, call);
    }

    /** 当前是否已被允许安装未知来源应用。 */
    @PluginMethod
    public void canInstall(PluginCall call) {
        JSObject r = new JSObject();
        r.put("allowed", isInstallAllowed());
        call.resolve(r);
    }

    /** 跳到系统设置里本应用的「安装未知应用」开关。 */
    @PluginMethod
    public void openInstallSettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getContext().getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("打不开设置页：" + e.getMessage());
        }
    }

    private boolean isInstallAllowed() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return getContext().getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    private boolean looksLikeApk(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] head = new byte[4];
            if (in.read(head) < 4) return false;
            return head[0] == 'P' && head[1] == 'K';
        } catch (Exception e) {
            return false;
        }
    }

    private void launchInstaller(File apk, PluginCall call) {
        try {
            if (!isInstallAllowed()) {
                // 没有权限：先去开，回来再点一次
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getContext().getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(i);
                call.reject("NEED_INSTALL_PERMISSION");
                return;
            }

            Uri uri = FileProvider.getUriForFile(getContext(),
                    getContext().getPackageName() + ".fileprovider", apk);

            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            getContext().startActivity(intent);
            call.resolve();
        } catch (Exception e) {
            call.reject("无法启动安装器：" + e.getMessage());
        }
    }
}
