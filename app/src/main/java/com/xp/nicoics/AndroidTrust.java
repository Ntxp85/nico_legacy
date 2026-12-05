package com.xp.nicoics;

import android.content.Context;
import java.io.InputStream;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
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
    private List<X509Certificate> bundledRoots;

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

    private static java.security.Provider bcProviderInstance;

    private static java.security.Provider bcProvider() {
        if (bcProviderInstance == null) {
            bcProviderInstance = new com.xp.nicoics.bc.jce.provider.BouncyCastleProvider();
        }
        return bcProviderInstance;
    }

    private List<X509Certificate> bundled() throws Exception {
        if (bundledRoots == null) {
            bundledRoots = new ArrayList<X509Certificate>();
            InputStream in = context.getAssets().open("ca-roots.pem");
            try {
                CertificateFactory cf = CertificateFactory.getInstance("X.509", bcProvider());
                Collection<? extends java.security.cert.Certificate> certs = cf.generateCertificates(in);
                for (java.security.cert.Certificate c : certs) {
                    bundledRoots.add((X509Certificate) c);
                }
            } finally {
                in.close();
            }
        }
        return bundledRoots;
    }

    // Chains already validated in this process, keyed by host + a SHA-256
    // fingerprint of the exact chain bytes. Playback opens 100+ connections
    // to the same hosts with the same chain; re-running path validation
    // (ECDSA/RSA verifies in pure Java) for every segment costs seconds per
    // connection on a 2.x-era CPU. Only a chain that passed the full check
    // below, hostname included, is ever cached.
    private static final java.util.Map<String, Boolean> VALIDATED =
            new java.util.HashMap<String, Boolean>();

    private static String fingerprint(X509Certificate[] chain, String host) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            for (X509Certificate c : chain) md.update(c.getEncoded());
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(host);
            sb.append('|');
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    public void check(X509Certificate[] chain, String host) throws Exception {
        if (chain == null || chain.length == 0) throw new Exception("empty certificate chain");
        String fp = fingerprint(chain, host);
        if (fp != null) {
            synchronized (VALIDATED) {
                if (VALIDATED.containsKey(fp)) return;
            }
        }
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
            // Fallback: validate against the bundled modern roots with a
            // hand-rolled chain walk (see verifyChain). Neither platform
            // validation path can be used on Android 2.1: the platform JCA
            // has no ECDSA Signature at all, and BouncyCastle's own PKIX
            // validator resolves its Signature engines through a helper that
            // looks the provider up BY NAME ("BC") — which on Android always
            // finds the framework's ancient built-in BC provider, never the
            // bundled one (a same-named provider cannot even be inserted).
            // Passing our provider INSTANCE to Signature.getInstance is the
            // one lookup that cannot be hijacked that way.
            try {
                CertificateFactory cf = CertificateFactory.getInstance("X.509", bcProvider());
                List<X509Certificate> list = new ArrayList<X509Certificate>();
                for (X509Certificate c : chain) {
                    // Re-parse with the BC factory so signature verification
                    // works with BC certificate/key objects throughout.
                    list.add((X509Certificate) cf.generateCertificate(
                            new java.io.ByteArrayInputStream(c.getEncoded())));
                }
                verifyChain(list, bundled());
                chainOk = true;
            } catch (Exception e) {
                throw new Exception("chain validation failed (platform: " + platformError + ", bundled: " + e + ")");
            }
        }
        checkHostname(chain[0], host);
        if (fp != null) {
            synchronized (VALIDATED) {
                VALIDATED.put(fp, Boolean.TRUE);
            }
        }
    }

    /**
     * Minimal RFC 5280 path validation: walk from the leaf up, at each step
     * finding the issuer among the presented certificates or the bundled
     * roots, checking validity, BasicConstraints for presented issuers, and
     * the signature (verified with the bundled BC provider instance). The
     * walk succeeds when it reaches a bundled root, either because a
     * presented certificate IS a bundled root or because a bundled root
     * signed the current certificate (the usual cross-signed-root shape:
     * the server presents the root's name/key under another root's
     * signature, and the bundled self-signed root completes the path).
     */
    private void verifyChain(List<X509Certificate> chain, List<X509Certificate> roots) throws Exception {
        X509Certificate current = chain.get(0);
        for (int hop = 0; hop < 8; hop++) {
            current.checkValidity();
            if (isBundledRoot(current, roots)) return;
            X509Certificate issuer = findIssuer(current, chain);
            boolean issuerIsRoot = false;
            if (issuer == null) {
                issuer = findIssuer(current, roots);
                issuerIsRoot = issuer != null;
            }
            if (issuer == null) {
                throw new Exception("no issuer found for " + current.getSubjectX500Principal().getName());
            }
            if (!issuerIsRoot && issuer.getBasicConstraints() < 0) {
                throw new Exception("issuer is not a CA: " + issuer.getSubjectX500Principal().getName());
            }
            if (issuerIsRoot) issuer.checkValidity();
            java.security.Signature sig =
                    java.security.Signature.getInstance(current.getSigAlgName(), bcProvider());
            sig.initVerify(issuer.getPublicKey());
            sig.update(current.getTBSCertificate());
            if (!sig.verify(current.getSignature())) {
                throw new Exception("bad signature on " + current.getSubjectX500Principal().getName());
            }
            if (issuerIsRoot) return;
            current = issuer;
        }
        throw new Exception("certificate chain too long");
    }

    private X509Certificate findIssuer(X509Certificate cert, List<X509Certificate> pool) {
        for (X509Certificate cand : pool) {
            if (cand == cert) continue;
            if (cert.getIssuerX500Principal().equals(cand.getSubjectX500Principal())) return cand;
        }
        return null;
    }

    private boolean isBundledRoot(X509Certificate cert, List<X509Certificate> roots) throws Exception {
        byte[] enc = cert.getEncoded();
        for (X509Certificate root : roots) {
            if (Arrays.equals(enc, root.getEncoded())) return true;
        }
        return false;
    }

    private void checkHostname(X509Certificate leaf, String host) throws Exception {
        StringBuilder names = new StringBuilder();
        // Parse the SAN extension from raw DER ourselves first: Android 2.1's
        // getSubjectAlternativeNames() throws CertificateParsingException on
        // any certificate whose SANs contain a wildcard ("DNS name must start
        // with a letter:'*'"), which is most modern certificates.
        for (String name : sanDnsNames(leaf)) {
            if (names.length() > 0) names.append(",");
            names.append(name);
            if (GuestHttps.hostnameMatches(name, host)) return;
        }
        if (names.length() == 0) {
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
        }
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

    /** dNSName entries of the subjectAltName extension (OID 2.5.29.17), read
     *  from the raw DER returned by getExtensionValue. Minimal DER walker:
     *  OCTET STRING -> SEQUENCE OF GeneralName; [2] (0x82) is a dNSName. */
    private static List<String> sanDnsNames(X509Certificate leaf) {
        List<String> out = new ArrayList<String>();
        try {
            byte[] ext = leaf.getExtensionValue("2.5.29.17");
            if (ext == null) return out;
            int[] pos = new int[]{0};
            if (derTag(ext, pos) != 0x04) return out; // OCTET STRING
            int len = derLen(ext, pos);
            if (len < 0 || pos[0] + len > ext.length) return out;
            int end = pos[0] + len;
            if (derTag(ext, pos) != 0x30) return out; // SEQUENCE
            int slen = derLen(ext, pos);
            if (slen < 0 || pos[0] + slen > end) return out;
            int send = pos[0] + slen;
            while (pos[0] < send) {
                int tag = derTag(ext, pos);
                int nlen = derLen(ext, pos);
                if (nlen < 0 || pos[0] + nlen > send) break;
                if (tag == 0x82) {
                    out.add(new String(ext, pos[0], nlen, "US-ASCII"));
                }
                pos[0] += nlen;
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static int derTag(byte[] b, int[] pos) {
        if (pos[0] >= b.length) return -1;
        return b[pos[0]++] & 0xff;
    }

    private static int derLen(byte[] b, int[] pos) {
        if (pos[0] >= b.length) return -1;
        int first = b[pos[0]++] & 0xff;
        if (first < 0x80) return first;
        int n = first & 0x7f;
        if (n == 0 || n > 2 || pos[0] + n > b.length) return -1;
        int len = 0;
        for (int i = 0; i < n; i++) len = (len << 8) | (b[pos[0]++] & 0xff);
        return len;
    }
}
