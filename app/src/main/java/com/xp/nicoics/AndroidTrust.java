package com.xp.nicoics;

import android.content.Context;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Verifies a TLS chain for the built-in TLS stack: first with the platform
 * trust manager (the 2012-era ICS CA store), and if that fails because the
 * root is newer than the device (Amazon Root CA, ISRG, ...), with a bundled
 * modern root bundle (assets/ca-roots.pem). Hostname is always checked.
 */
public class AndroidTrust implements GuestHttps.TrustCheck {
    private final Context context;
    private X509TrustManager platform;
    private Set<TrustAnchor> bundledAnchors;

    public AndroidTrust(Context context) {
        this.context = context.getApplicationContext();
    }

    private X509TrustManager platform() throws Exception {
        if (platform == null) {
            TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            f.init((KeyStore) null);
            for (TrustManager tm : f.getTrustManagers()) {
                if (tm instanceof X509TrustManager) platform = (X509TrustManager) tm;
            }
        }
        return platform;
    }

    private Set<TrustAnchor> bundled() throws Exception {
        if (bundledAnchors == null) {
            bundledAnchors = new HashSet<TrustAnchor>();
            InputStream in = context.getAssets().open("ca-roots.pem");
            try {
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                Collection<? extends java.security.cert.Certificate> certs = cf.generateCertificates(in);
                for (java.security.cert.Certificate c : certs) {
                    bundledAnchors.add(new TrustAnchor((X509Certificate) c, null));
                }
            } finally {
                in.close();
            }
        }
        return bundledAnchors;
    }

    public void check(X509Certificate[] chain, String host) throws Exception {
        if (chain == null || chain.length == 0) throw new Exception("empty certificate chain");
        boolean chainOk = false;
        String platformError = null;
        try {
            String auth = "EC".equals(chain[0].getPublicKey().getAlgorithm()) ? "ECDHE_ECDSA" : "ECDHE_RSA";
            platform().checkServerTrusted(chain, auth);
            chainOk = true;
        } catch (Exception e) {
            platformError = e.toString();
        }
        if (!chainOk) {
            // Fallback: validate against the bundled modern roots.
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            List<X509Certificate> list = new ArrayList<X509Certificate>(Arrays.asList(chain));
            CertPath path = cf.generateCertPath(list);
            PKIXParameters params = new PKIXParameters(bundled());
            params.setRevocationEnabled(false);
            try {
                CertPathValidator.getInstance("PKIX").validate(path, params);
                chainOk = true;
            } catch (Exception e) {
                throw new Exception("chain validation failed (platform: " + platformError + ", bundled: " + e + ")");
            }
        }
        checkHostname(chain[0], host);
    }

    private void checkHostname(X509Certificate leaf, String host) throws Exception {
        StringBuilder names = new StringBuilder();
        try {
            Collection<List<?>> sans = leaf.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> san : sans) {
                    if (san.size() >= 2 && Integer.valueOf(2).equals(san.get(0))) { // type 2 = dNSName
                        String name = String.valueOf(san.get(1));
                        if (names.length() > 0) names.append(",");
                        names.append(name);
                        if (GuestHttps.hostnameMatches(name, host)) return;
                    }
                }
            }
        } catch (Exception ignored) {}
        String dn = leaf.getSubjectX500Principal().getName();
        for (String part : dn.split(",")) {
            String p = part.trim();
            if (p.startsWith("CN=")) {
                String cn = p.substring(3);
                if (names.length() > 0) names.append(",");
                names.append(cn);
                if (GuestHttps.hostnameMatches(cn, host)) return;
            }
        }
        throw new Exception("hostname mismatch: " + host + " cert=[" + names + "]");
    }
}
