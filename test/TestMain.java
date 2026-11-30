import com.xp.nicoics.GuestHttps;
import java.io.*;
import java.net.*;
import java.security.cert.X509Certificate;
import java.util.Base64;

/** Desktop protocol test for GuestHttps through this sandbox's CONNECT proxy.
 *  Trust check is permissive here (prints the chain); the Android app uses
 *  AndroidTrust instead. This validates handshake + HTTP, not trust. */
public class TestMain {
    public static void main(String[] args) throws Exception {
        GuestHttps.socketOpener = new GuestHttps.SocketOpener() {
            public Socket open(String host, int port) throws IOException {
                // via the local python relay (test/relay.py), which owns the CONNECT tunnel
                Socket s = new Socket();
                s.connect(new InetSocketAddress("127.0.0.1", 18080), 15000);
                OutputStream out = s.getOutputStream();
                out.write(("HOST " + host + ":" + port + "\n").getBytes("ISO-8859-1"));
                out.flush();
                return s;
            }
        };
        GuestHttps.trustCheck = new GuestHttps.TrustCheck() {
            public void check(X509Certificate[] chain, String host) {
                System.out.println("chain for " + host + ":");
                for (X509Certificate c : chain) {
                    System.out.println("  subject=" + c.getSubjectX500Principal().getName()
                        + " issuer=" + c.getIssuerX500Principal().getName());
                }
            }
        };
        String[] urls = {
            "https://snapshot.search.nicovideo.jp/api/v2/snapshot/video/contents/search?q=%E5%8D%83%E6%9C%AC%E6%A1%9C&targets=title&fields=contentId,title,viewCounter&_sort=-viewCounter&_limit=2&_context=test",
            "https://ext.nicovideo.jp/api/getthumbinfo/sm9",
            "https://nicovideo.cdn.nimg.jp/thumbnails/9/9"
        };
        for (String u : urls) {
            GuestHttps.Response r = GuestHttps.get(u, "NicoICS/0.2-test");
            System.out.println("GET " + u.substring(0, Math.min(70, u.length())) + "... -> " + r.status
                + " " + (r.contentType == null ? "" : r.contentType) + " " + r.body.length + " bytes");
            System.out.println("  head: " + new String(r.body, 0, Math.min(160, r.body.length), "UTF-8").replace('\n', ' '));
        }
        System.out.println("ALL OK");
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c, prev = -1;
        while ((c = in.read()) >= 0) {
            if (prev == '\r' && c == '\n') {
                byte[] a = b.toByteArray();
                return new String(a, 0, a.length - 1, "ISO-8859-1");
            }
            b.write(c); prev = c;
        }
        return b.size() > 0 ? new String(b.toByteArray(), "ISO-8859-1") : null;
    }
}
