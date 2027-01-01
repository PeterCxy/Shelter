package net.typeblog.shelter.rebuild;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;

// Persists the current operation (and a short history) in the private storage of the personal
// profile. Files are replaced atomically and carry a checksum, and one older generation is kept
// around. Falling back to an older generation is harmless: no state ever leads to the removal of
// a profile without a fresh confirmation by the user.
public class RebuildStateStore {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int MAX_SIZE = 32 * 1024 * 1024;
    private static final int MAX_HISTORY = 20;

    private final File mDir;
    private final File mOperationFile;
    private final File mHistoryFile;

    public RebuildStateStore(File dir) {
        mDir = dir;
        mOperationFile = new File(dir, "operation.json");
        mHistoryFile = new File(dir, "history.json");
    }

    public synchronized void save(RebuildOperation op) throws IOException {
        try {
            write(mOperationFile, op.toJson().toString());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    // null if there is none. Throws if there is one that we can't make sense of.
    public synchronized RebuildOperation load() throws IOException {
        if (!mOperationFile.exists() && !backupOf(mOperationFile).exists()) return null;
        try {
            return RebuildOperation.fromJson(new JSONObject(read(mOperationFile)));
        } catch (IOException | JSONException e) {
            try {
                return RebuildOperation.fromJson(new JSONObject(read(backupOf(mOperationFile))));
            } catch (JSONException e2) {
                throw new IOException(e2);
            }
        }
    }

    public synchronized void clear() {
        mOperationFile.delete();
        backupOf(mOperationFile).delete();
    }

    public synchronized JSONArray loadHistory() {
        try {
            return new JSONArray(read(mHistoryFile));
        } catch (IOException | JSONException e) {
            return new JSONArray();
        }
    }

    // Most recent first. Retrying an operation replaces its previous record.
    public synchronized void addHistory(RebuildOperation op) throws IOException {
        try {
            JSONObject record = new JSONObject()
                    .put("id", op.id)
                    .put("createdAt", op.createdAt)
                    .put("finishedAt", op.finishedAt)
                    .put("state", op.state.name())
                    .put("restored", op.countStatus(AppEntry.Status.RESTORED, AppEntry.Status.ALREADY_PRESENT))
                    .put("failed", op.countStatus(AppEntry.Status.FAILED))
                    .put("manual", op.countStatus(AppEntry.Status.NEEDS_MANUAL_INSTALL))
                    .put("skipped", op.countStatus(AppEntry.Status.SKIPPED));
            JSONArray history = new JSONArray().put(record);
            JSONArray old = loadHistory();
            for (int i = 0; i < old.length() && history.length() < MAX_HISTORY; i++) {
                if (!op.id.equals(old.getJSONObject(i).optString("id"))) {
                    history.put(old.getJSONObject(i));
                }
            }
            write(mHistoryFile, history.toString());
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    public synchronized void clearHistory() {
        mHistoryFile.delete();
        backupOf(mHistoryFile).delete();
    }

    private static File backupOf(File file) {
        return new File(file.getPath() + ".bak");
    }

    // File format: SHA-256 of the content, a line break, then the content itself
    private void write(File file, String content) throws IOException {
        if (!mDir.isDirectory() && !mDir.mkdirs()) throw new IOException("Cannot create directory");
        byte[] bytes = content.getBytes(UTF8);
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream os = new FileOutputStream(tmp)) {
            os.write((JsonUtil.hex(JsonUtil.sha256().digest(bytes)) + "\n").getBytes(UTF8));
            os.write(bytes);
            os.getFD().sync();
        }
        if (file.exists() && !file.renameTo(backupOf(file))) throw new IOException("Cannot keep old state");
        if (!tmp.renameTo(file)) throw new IOException("Cannot replace state");
    }

    private static String read(File file) throws IOException {
        String text;
        try (InputStream is = new FileInputStream(file)) {
            text = JsonUtil.readText(is, MAX_SIZE);
        }
        int newline = text.indexOf('\n');
        if (newline < 0) throw new IOException("Truncated file");
        String content = text.substring(newline + 1);
        if (!JsonUtil.hex(JsonUtil.sha256().digest(content.getBytes(UTF8))).equals(text.substring(0, newline))) {
            throw new IOException("Checksum mismatch");
        }
        return content;
    }
}
