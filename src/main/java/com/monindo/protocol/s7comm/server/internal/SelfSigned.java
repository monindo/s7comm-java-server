package com.monindo.protocol.s7comm.server.internal;

import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.codec.Writer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** Makes a key and a certificate that signs itself: X.509 version 3, P-256 and SHA-256. */
public final class SelfSigned {

    private static final int INTEGER = 0x02;
    private static final int BITS = 0x03;
    private static final int OCTETS = 0x04;
    private static final int UTF8 = 0x0C;
    private static final int TIME = 0x18;
    private static final int SEQUENCE = 0x30;
    private static final int SET = 0x31;
    private static final int VERSION = 0xA0;
    private static final int EXTENSIONS = 0xA3;
    private static final int DNS_NAME = 0x82;
    private static final int IP_ADDRESS = 0x87;
    private static final S7Data ECDSA_SHA256 = S7Data.ofHex("300a06082a8648ce3d040302");
    private static final S7Data COMMON_NAME = S7Data.ofHex("0603550403");
    private static final S7Data SUBJECT_ALTERNATIVE_NAME = S7Data.ofHex("0603551d11");
    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'")
            .withZone(ZoneOffset.UTC);
    private static final int SERIAL = 16;

    private SelfSigned() {
    }

    private static S7Data der(int tag, S7Data... parts) {
        Writer content = new Writer();
        for (S7Data p : parts) {
            content.octets(p);
        }
        int n = content.size();
        Writer w = new Writer().u8(tag);
        if (n < 0x80) {
            w.u8(n);
        } else if (n < 0x100) {
            w.u8(0x81).u8(n);
        } else {
            w.u8(0x82).u16(n);
        }
        return w.octets(content.data()).data();
    }

    private static S7Data ascii(String s) {
        return S7Data.of(s.getBytes(StandardCharsets.UTF_8));
    }

    private static S7Data alternative(String name) throws IOException {
        boolean literal = name.matches("[0-9.]+") || name.contains(":");
        return literal ? der(IP_ADDRESS, S7Data.of(InetAddress.getByName(name).getAddress())) : der(DNS_NAME, ascii(name));
    }

    /**
     * Makes a store with one key entry.
     *
     * @param name     the common name, also the host name or the address that the certificate is for
     * @param from     the start of the validity
     * @param to       the end of the validity
     * @param password protects the key in the store
     * @return the store
     * @throws GeneralSecurityException if the platform has no P-256
     * @throws IOException              if the name is an address that does not exist
     */
    public static KeyStore create(String name, Instant from, Instant to, char[] password)
            throws GeneralSecurityException, IOException {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair pair = g.generateKeyPair();
        S7Data who = der(SEQUENCE, der(SET, der(SEQUENCE, COMMON_NAME, der(UTF8, ascii(name)))));
        BigInteger serial = new BigInteger(SERIAL * 8 - 1, new SecureRandom()).setBit(0);
        S7Data tbs = der(SEQUENCE,
                der(VERSION, der(INTEGER, S7Data.of(new byte[] {2}))),
                der(INTEGER, S7Data.of(serial.toByteArray())),
                ECDSA_SHA256, who,
                der(SEQUENCE, der(TIME, ascii(FORMAT.format(from))), der(TIME, ascii(FORMAT.format(to)))),
                who, S7Data.of(pair.getPublic().getEncoded()),
                der(EXTENSIONS, der(SEQUENCE, der(SEQUENCE, SUBJECT_ALTERNATIVE_NAME,
                        der(OCTETS, der(SEQUENCE, alternative(name)))))));
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(pair.getPrivate());
        s.update(tbs.bytes());
        S7Data all = der(SEQUENCE, tbs, ECDSA_SHA256, der(BITS, S7Data.of(new byte[] {0}), S7Data.of(s.sign())));
        Certificate c = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(all.bytes()));
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("s7", pair.getPrivate(), password, new Certificate[] {c});
        return store;
    }
}
