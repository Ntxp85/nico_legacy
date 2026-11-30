package com.xp.nicoics;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import java.util.HashMap;
import java.util.Map;

import org.json.JSONObject;

/**
 * Login by importing a browser session.
 *
 * Password login is no longer possible from a native app: the old
 * account.nicovideo.jp/api/v1/login route is gone (404), and the current
 * auth API (api.id.nicovideo.jp/v1/auth/with-password) requires a Cloudflare
 * Turnstile token that only a real browser can produce (verified: 403
 * "invalid turnstile token" without one). So the user pastes the
 * user_session cookie value from their logged-in browser instead; the
 * session is verified against nvapi /v1/users/me and then persisted.
 */
public class LoginActivity extends Activity {

    private EditText sessionInput;
    private TextView status;
    private Button loginButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_login);
        Net.init(this);
        sessionInput = findViewById(R.id.session_input);
        status = findViewById(R.id.login_status);
        loginButton = findViewById(R.id.login_button);
        if (GuestHttps.hasCookie("user_session")) {
            status.setText(R.string.login_status_already);
        }
        loginButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doImport(); }
        });
    }

    private void doImport() {
        String text = sessionInput.getText().toString().trim();
        final String session = extractCookieValue(text, "user_session");
        final String secure = extractCookieValue(text, "user_session_secure");
        if (session == null || session.length() < 10) {
            status.setText(R.string.login_session_missing);
            return;
        }
        loginButton.setEnabled(false);
        status.setText(R.string.login_verifying);
        new Thread(new Runnable() {
            @Override public void run() {
                GuestHttps.setCookie("user_session", session);
                if (secure != null && secure.length() >= 10) {
                    GuestHttps.setCookie("user_session_secure", secure);
                }
                try {
                    Map<String, String> h = new HashMap<String, String>();
                    h.put("X-Frontend-ID", "6");
                    h.put("X-Frontend-Version", "0");
                    GuestHttps.Response r = GuestHttps.get(
                            "https://nvapi.nicovideo.jp/v1/users/me", h);
                    JSONObject root = new JSONObject(r.text());
                    JSONObject meta = root.optJSONObject("meta");
                    int code = (meta != null) ? meta.optInt("status", 0) : 0;
                    if (code == 200) {
                        JSONObject data = root.optJSONObject("data");
                        String nick = (data != null) ? data.optString("nickname", "") : "";
                        Net.saveCookies(LoginActivity.this);
                        uiDone(true, (!nick.isEmpty())
                                ? getString(R.string.login_success, nick)
                                : getString(R.string.login_success_nickname_unknown));
                    } else {
                        GuestHttps.removeCookie("user_session");
                        GuestHttps.removeCookie("user_session_secure");
                        uiDone(false, getString(R.string.login_invalid, r.status, summarize(r.text())));
                    }
                } catch (final Exception e) {
                    GuestHttps.removeCookie("user_session");
                    GuestHttps.removeCookie("user_session_secure");
                    uiDone(false, getString(R.string.login_error, String.valueOf(e.getMessage())));
                }
            }
        }).start();
    }

    /** Extract "name=value" from pasted text; if the text has no cookie
     *  syntax at all, treat the whole text as the value itself. */
    static String extractCookieValue(String text, String name) {
        if (text == null) return null;
        int i = 0;
        while (true) {
            int idx = text.indexOf(name + "=", i);
            if (idx < 0) break;
            if (idx == 0 || !isNameChar(text.charAt(idx - 1))) {
                int start = idx + name.length() + 1;
                int end = start;
                while (end < text.length()) {
                    char c = text.charAt(end);
                    if (c == ';' || c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '"') break;
                    end++;
                }
                if (end > start) return text.substring(start, end);
            }
            i = idx + 1;
        }
        if ("user_session".equals(name) && text.indexOf('=') < 0 && text.indexOf(';') < 0) {
            String v = text.replace("\"", "").trim();
            return (!v.isEmpty()) ? v : null;
        }
        return null;
    }

    private static boolean isNameChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '-';
    }

    private String summarize(String body) {
        if (body == null) return "";
        String s = body.replace('\n', ' ');
        return (s.length() <= 220) ? s : s.substring(0, 220) + "…";
    }

    private void uiDone(final boolean ok, final String message) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                loginButton.setEnabled(true);
                status.setText(message);
                if (ok) {
                    Toast.makeText(LoginActivity.this, R.string.toast_logged_in, Toast.LENGTH_SHORT).show();
                    finish();
                }
            }
        });
    }
}
