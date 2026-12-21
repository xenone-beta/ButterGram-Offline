package org.telegram.messenger;

import android.net.Uri;
import android.webkit.WebResourceResponse;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;

/** Packaged mini apps. Only the matching bot's main frame can use its own API. */
public final class ButterGramStudio {
    private ButterGramStudio() {}

    public static String origin(long botId) {
        String app = ButterGramOffline.miniApp(botId);
        return app == null ? null : "https://" + app + ".buttergram.invalid";
    }

    public static WebResourceResponse asset(long botId, Uri uri) {
        String origin = origin(botId);
        if (origin == null || !origin.equals(uri.getScheme() + "://" + uri.getAuthority()))
            return null;
        try {
            String name = ButterGramOffline.miniApp(botId);
            String path = uri.getPath();
            if ("/".equals(path) || "/bridge.js".equals(path)) {
                String file = "/".equals(path) ? name + ".html" : "bridge.js";
                InputStream stream =
                        ApplicationLoader.applicationContext.getAssets().open("studio/" + file);
                return new WebResourceResponse(
                        file.endsWith(".js") ? "application/javascript" : "text/html",
                        "UTF-8",
                        stream);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return new WebResourceResponse(
                "text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
    }

    public static String dispatch(int account, long botId, String payload) {
        int id = 0;
        try {
            JSONObject q = new JSONObject(payload);
            id = q.getInt("id");
            String app = ButterGramOffline.miniApp(botId);
            String path = q.getString("path");
            if (app == null
                    || !path.startsWith("/api/")
                    || !("index".equals(app)
                            ? !path.startsWith("/api/fragment") && !path.startsWith("/api/stickers")
                            : path.equals("/api/" + app))) throw new IllegalArgumentException();
            byte[] body =
                    q.has("raw")
                            ? android.util.Base64.decode(
                                    q.getString("raw"), android.util.Base64.DEFAULT)
                            : q.optString("body", "{}").getBytes("UTF-8");
            String result = ButterGramOffline.miniApi(account, path, q.optString("query"), body);
            return "[" + id + "," + result + "]";
        } catch (Throwable e) {
            FileLog.e(e);
            return "[" + id + ",{\"ok\":false,\"error\":\"Не удалось обработать запрос\"}]";
        }
    }
}
