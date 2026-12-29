package de.chriscohnen.islandr.acl;

import de.chriscohnen.islandr.tls.SelfSignedCert;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * As much of an RDP server as {@link RdpProxyEndpoint} talks to: it answers the
 * X.224 connection request, upgrades to TLS and then echoes every byte.
 */
final class FakeRdpServer implements AutoCloseable {

    /** TPKT header, then an X.224 connection request without cookie or negotiation. */
    private static final byte[] X224_REQUEST = {3, 0, 0, 11, 6, (byte) 0xe0, 0, 0, 0, 0, 0};
    private static final byte[] X224_CONFIRM = {3, 0, 0, 11, 6, (byte) 0xd0, 0, 0, 0, 0, 0};

    private final ServerSocket listener;
    private final SSLContext tls;
    private final CompletableFuture<Void> disconnected = new CompletableFuture<>();

    private FakeRdpServer(ServerSocket listener, SSLContext tls) {
        this.listener = listener;
        this.tls = tls;
    }

    static FakeRdpServer start() throws Exception {
        FakeRdpServer server = new FakeRdpServer(
                new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")), serverContext());
        Thread.ofVirtual().start(server::serveOne);
        return server;
    }

    int port() { return listener.getLocalPort(); }

    /** Completes once the proxy has closed its connection to this server. */
    CompletableFuture<Void> disconnected() { return disconnected; }

    /** What the browser client sends first: version, destination, X.224 request. */
    static byte[] cleanPathRequest() {
        return der(0x30, concat(
                der(0xa0, der(0x02, new byte[]{0x0d, 0x3e})),
                der(0xa2, der(0x0c, "ignored:3389".getBytes(StandardCharsets.UTF_8))),
                der(0xa6, der(0x04, X224_REQUEST))));
    }

    @Override
    public void close() throws IOException { listener.close(); }

    private void serveOne() {
        try (Socket tcp = listener.accept()) {
            tcp.getInputStream().readNBytes(X224_REQUEST.length);
            tcp.getOutputStream().write(X224_CONFIRM);
            tcp.getOutputStream().flush();
            try (SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket(tcp, null, tcp.getPort(), true)) {
                socket.setUseClientMode(false);
                socket.startHandshake();
                InputStream in = socket.getInputStream();
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) > 0) socket.getOutputStream().write(buf, 0, n);
            }
        } catch (IOException e) {
            // The proxy went away, or the test never connected.
        } finally {
            disconnected.complete(null);
        }
    }

    private static SSLContext serverContext() throws Exception {
        SelfSignedCert.Material material = SelfSignedCert.generate(List.of("rdp.test"), 1);
        Certificate cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(material.certPem().getBytes(StandardCharsets.US_ASCII)));
        String key = material.keyPem().replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
        PrivateKey privateKey = KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(key)));
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("rdp", privateKey, new char[0], new Certificate[]{cert});
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, new char[0]);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }

    /** Short form only: everything built here is shorter than 128 bytes. */
    private static byte[] der(int tag, byte[] content) {
        return concat(new byte[]{(byte) tag, (byte) content.length}, content);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }
}
