package io.github.cordihost.test;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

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
            finish();
            return;
        }
        android.webkit.CookieManager.getInstance().setAcceptCookie(false);
        web = new WebView(this);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (TARGET.equals(request.getUrl().toString())) return null;
                return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
            }

            @Override public void onPageFinished(WebView view, String url) {
                view.setContentDescription(view.getTitle());
            }
        });
        setContentView(web);
        web.loadUrl(TARGET);
    }

    @Override protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
