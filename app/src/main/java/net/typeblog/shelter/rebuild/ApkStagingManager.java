package net.typeblog.shelter.rebuild;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

// Keeps copies of APKs that would disappear together with the work profile.
// The layout is <root>/<operation ID>/<hash of package name>/<index>.apk. No part of any path
// ever comes from the work profile, so there is nothing that could traverse out of the directory.
public class ApkStagingManager {
    public interface ApkSource {
        InputStream open(int index) throws IOException;
    }

    public interface ProgressListener {
        // Throwing from here aborts the copy
        void onBytesCopied(long delta) throws IOException;
    }

    private static final int BUFFER_SIZE = 256 * 1024;

    private final File mRoot;

    public ApkStagingManager(File root) {
        mRoot = root;
    }

    public long getFreeSpace() {
        mRoot.mkdirs();
        return mRoot.getUsableSpace();
    }

    private File appDir(String operationId, String packageName) {
        byte[] hash = JsonUtil.sha256().digest(packageName.getBytes(Charset.forName("UTF-8")));
        return new File(new File(mRoot, operationId), JsonUtil.hex(hash));
    }

    public List<File> getFiles(String operationId, AppEntry app) {
        List<File> ret = new ArrayList<>();
        for (int i = 0; i < app.staged.size(); i++) {
            ret.add(new File(appDir(operationId, app.packageName), i + ".apk"));
        }
        return ret;
    }

    public void stage(String operationId, AppEntry app, ApkSource source, ProgressListener listener) throws IOException {
        deleteApp(operationId, app);
        File dir = appDir(operationId, app.packageName);
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("Cannot create staging directory");

        boolean success = false;
        try {
            List<AppEntry.StagedApk> staged = new ArrayList<>();
            byte[] buffer = new byte[BUFFER_SIZE];
            for (int i = 0; i < app.apkSizes.size(); i++) {
                long expected = app.apkSizes.get(i);
                MessageDigest digest = JsonUtil.sha256();
                long size = 0;
                File file = new File(dir, i + ".apk");
                try (InputStream is = source.open(i); FileOutputStream os = new FileOutputStream(file)) {
                    int n;
                    while ((n = is.read(buffer)) > -1) {
                        size += n;
                        if (size > expected) throw new IOException("APK is larger than expected");
                        os.write(buffer, 0, n);
                        digest.update(buffer, 0, n);
                        listener.onBytesCopied(n);
                    }
                    os.getFD().sync();
                }
                if (size != expected) throw new IOException("APK is incomplete");
                staged.add(new AppEntry.StagedApk(size, JsonUtil.hex(digest.digest())));
            }
            app.staged = staged;
            success = true;
        } finally {
            if (!success) deleteApp(operationId, app);
        }
    }

    // Read everything back from the disk and compare. Also makes sure that each file is a
    // complete archive, because that is the only check available for splits on their own.
    public boolean verify(String operationId, AppEntry app) {
        if (app.staged.isEmpty() || app.staged.size() != app.splitCount + 1) return false;
        List<File> files = getFiles(operationId, app);
        byte[] buffer = new byte[BUFFER_SIZE];
        for (int i = 0; i < files.size(); i++) {
            File file = files.get(i);
            AppEntry.StagedApk expected = app.staged.get(i);
            if (file.length() != expected.size) return false;
            MessageDigest digest = JsonUtil.sha256();
            try (InputStream is = new FileInputStream(file); ZipFile zip = new ZipFile(file)) {
                if (zip.getEntry("AndroidManifest.xml") == null) return false;
                int n;
                while ((n = is.read(buffer)) > -1) digest.update(buffer, 0, n);
            } catch (IOException e) {
                return false;
            }
            if (!JsonUtil.hex(digest.digest()).equals(expected.sha256)) return false;
        }
        return true;
    }

    public void deleteApp(String operationId, AppEntry app) {
        app.staged = new ArrayList<>();
        deleteRecursively(appDir(operationId, app.packageName));
    }

    // Remove everything except what belongs to the given operation (null for none)
    public void deleteAllExcept(String operationId) {
        File[] children = mRoot.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (!child.getName().equals(operationId)) deleteRecursively(child);
        }
    }

    public long getUsedSpace() {
        return sizeOf(mRoot);
    }

    private static long sizeOf(File file) {
        File[] children = file.listFiles();
        if (children == null) return file.length();
        long ret = 0;
        for (File child : children) ret += sizeOf(child);
        return ret;
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }
}
