package io.github.cordihost.test;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayInputStream;

/** Separate test APK, process and Android UID. Only the fixed test page
 * may be loaded. No cookies, scripts, external files or host app APIs. */
public final class LoopbackBrowser extends Activity {
    private static final String TARGET = "http://127.0.0.1:18765/";
    private WebView web;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = getIntent();
        if (!Intent.ACTION_VIEW.equals(intent.getAction()) || !intent.hasCategory(Intent.CATEGORY_BROWSABLE)
                || !TARGET.equals(intent.getDataString())) {
            Log.e("CordiCheck", "Unexpected browser intent");
            finish();
            return;
        }
        Log.i("CordiCheck", "Loading " + TARGET + " from " + getPackageName() + " uid=" + android.os.Process.myUid());
        android.webkit.CookieManager.getInstance().setAcceptCookie(false);
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        // WebView exposes a virtual accessibility tree. Surface the actual
        // document title in a native toolbar, as a browser would.
        TextView title = new TextView(this);
        title.setPadding(36, 110, 36, 32);
        title.setText(TARGET);
        title.setTextSize(18);
        container.addView(title, -1, -2);
        web = new WebView(this);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onReceivedTitle(WebView view, String value) {
                if (TARGET.equals(view.getUrl())) title.setText(value);
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (TARGET.equals(request.getUrl().toString())) return null;
                return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) Log.e("CordiCheck", "WebView error " + error.getErrorCode() + " " + error.getDescription());
            }

            @Override public void onPageFinished(WebView view, String url) {
                Log.i("CordiCheck", "WebView finished " + url + " title=" + view.getTitle());
                if (TARGET.equals(url) && view.getTitle() != null) title.setText(view.getTitle());
            }
        });
        container.addView(web, -1, -1);
        setContentView(container);
        web.loadUrl(TARGET);
    }

    @Override protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
