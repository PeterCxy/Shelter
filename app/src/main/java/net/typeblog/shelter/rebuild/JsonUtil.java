package net.typeblog.shelter.rebuild;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

public class JsonUtil {
    private JsonUtil() {}

    public static List<String> toStringList(JSONArray array) throws JSONException {
        List<String> ret = new ArrayList<>();
        if (array == null) return ret;
        for (int i = 0; i < array.length(); i++) ret.add(array.getString(i));
        return ret;
    }

    // Only meant for our own metadata; APKs are always streamed
    public static String readText(InputStream is, int limit) throws IOException {
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int n;
        while ((n = is.read(buffer)) > -1) {
            os.write(buffer, 0, n);
            if (os.size() > limit) throw new IOException("Metadata too large");
        }
        return os.toString("UTF-8");
    }

    public static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // Guaranteed to exist by the platform
        }
    }

    public static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
