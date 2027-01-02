package com.taplus.inject;

import android.graphics.Matrix;
import android.net.Uri;
import android.text.Html;
import android.view.View;
import android.webkit.WebView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import org.xml.sax.Attributes;
import org.xml.sax.helpers.DefaultHandler;

/** Source metadata stays in the browser process, never in the layout broadcast. */
final class WebImage {
    static final class Page {
        final WeakReference<View> view;
        final WeakReference<Object> session;
        final String url;
        final float zoom;

        private Page(View view, Object session, String url, float zoom) {
            this.view = new WeakReference<>(view);
            this.session = new WeakReference<>(session);
            this.url = url;
            this.zoom = zoom;
        }

        static Page snapshot(View view) {
            try {
                if (dev.dragshare.catcher.Bridge.isWebViewLike(view)) {
                    String url = view instanceof WebView ? ((WebView) view).getUrl()
                            : (String) view.getClass().getMethod("getUrl").invoke(view);
                    return url == null ? null : new Page(view, view, url, 1);
                }
                Object session = view.getClass().getMethod("getSession").invoke(view);
                if (session == null) return null;
                Class<?> type = session.getClass();
                Object settings = type.getMethod("getSettings").invoke(session);
                if (!Boolean.FALSE.equals(settings.getClass().getMethod("getUsePrivateMode").invoke(settings))) return null;
                java.lang.reflect.Field field = type.getDeclaredField("mStateCache");
                field.setAccessible(true);
                List<?> state = (List<?>) field.get(session);
                int index = (int) state.getClass().getMethod("getCurrentIndex").invoke(state);
                if (index < 0 || index >= state.size()) return null;
                Object item = state.get(index);
                java.lang.reflect.Method getUri = item.getClass().getMethod("getUri");
                getUri.setAccessible(true); // SessionStateItem is private in GeckoView.
                Uri page = PickedMedia.parseUri((String) getUri.invoke(item));
                if (page == null || !"https".equals(page.getScheme()) || page.getQuery() != null) return null;
                Matrix matrix = new Matrix();
                type.getMethod("getClientToScreenMatrix", Matrix.class).invoke(session, matrix);
                float zoom = matrix.mapRadius(1);
                return zoom > 0 ? new Page(view, session, page.toString(), zoom) : null;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }

        boolean current(View root) {
            View host = view.get();
            if (host == null || !host.isShown() || host.getRootView() != root) return false;
            Page now = snapshot(host);
            return now != null && session.get() == now.session.get() && url.equals(now.url);
        }
    }

    final Page page;
    final Uri direct;
    private final String id, alt;
    private final int width;

    WebImage(Page page, String src) {
        this.page = page;
        Uri uri = PickedMedia.parseUri(src);
        direct = uri != null && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) ? uri : null;
        id = alt = null;
        width = 0;
    }

    WebImage(Page page, String id, String alt, int pixels) {
        this.page = page;
        this.id = id;
        this.alt = alt;
        width = Math.round(pixels / page.zoom);
        direct = null;
    }

    // Gecko exposes the accessible name and DOM id, not currentSrc. Only resolve a
    // uniquely identifiable static image on the selected public page, on demand.
    Uri resolveGecko() throws Exception {
        URL url = new URL(page.url);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(2500);
            connection.setReadTimeout(2500);
            connection.setUseCaches(false);
            int limit = 1024 * 1024;
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > limit) return null;
            String type = connection.getContentType();
            if (type == null || !"text/html".equalsIgnoreCase(type.split(";", 2)[0].trim())) return null;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream in = connection.getInputStream()) {
                PickedMedia.copy(in, bytes, android.os.SystemClock.elapsedRealtime() + 3500, limit);
            }
            return match(url, bytes.toString("UTF-8"), id, alt, width);
        } finally {
            connection.disconnect();
        }
    }

    static Uri match(URL page, String html, String id, String alt, int width) throws Exception {
        // Use Android's HTML parser for quoting, entities and script/comment handling.
        class Images extends DefaultHandler {
            boolean ambiguous, picture;
            String src;

            @Override public void startElement(String ns, String tag, String qName, Attributes attrs) {
                if ("base".equals(tag) && attrs.getValue("href") != null) ambiguous = true;
                if ("picture".equals(tag)) picture = true;
                if (!"img".equals(tag)) return;
                boolean byId = id != null && !id.isEmpty();
                if (byId ? !id.equals(attrs.getValue("id")) : alt.isEmpty() || !alt.equals(attrs.getValue("alt"))) return;
                String size = attrs.getValue("width");
                boolean sized = size == null ? byId : size.matches("[0-9]{1,6}") && Math.abs(Integer.parseInt(size) - width) <= 1;
                if (!sized || src != null || picture || attrs.getValue("srcset") != null || attrs.getValue("src") == null) {
                    ambiguous = true;
                }
                src = attrs.getValue("src");
            }

            @Override public void endElement(String ns, String tag, String qName) {
                if ("picture".equals(tag)) picture = false;
            }
        }
        Images images = new Images();
        Html.fromHtml("<taplus>" + html, Html.FROM_HTML_MODE_COMPACT, null, (open, tag, text, parser) -> {
            if (open && "taplus".equals(tag)) parser.setContentHandler(images);
        });
        if (images.ambiguous || images.src == null || images.src.trim().isEmpty()) return null;
        URL source = new URL(page, images.src);
        if (!"https".equals(source.getProtocol()) || !page.getHost().equalsIgnoreCase(source.getHost())
                || page.getPort() != source.getPort()) return null;
        return PickedMedia.parseUri(source.toString());
    }
}
