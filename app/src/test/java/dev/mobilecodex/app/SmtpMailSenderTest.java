package dev.mobilecodex.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.Provider;
import java.security.Security;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import org.json.JSONObject;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class SmtpMailSenderTest {
    private static final String USER = "sender+android@example.invalid";
    private static final String SECRET = "fixture-only";
    private static final String RECIPIENT = "recipient@example.invalid";
    private static final String JDK_TLS = "SunJSSE";
    @ClassRule public static final TemporaryFolder TEMP = new TemporaryFolder();
    private static SSLContext serverContext;
    private static SSLSocketFactory clientFactory;
    private static Provider androidProvider;
    private static int androidProviderPosition;

    @BeforeClass public static void setupTrustedLocalFixture() throws Exception {
        // Robolectric's Conscrypt also intercepts the JDK TLS provider's EC parameters.
        androidProvider = Security.getProvider("Conscrypt");
        if (androidProvider != null) {
            androidProviderPosition = Arrays.asList(Security.getProviders()).indexOf(androidProvider) + 1;
            Security.removeProvider(androidProvider.getName());
        }
        Path keyStorePath = TEMP.getRoot().toPath().resolve("smtp.p12");
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        Process generate = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "smtp", "-keyalg", "RSA",
            "-keysize", "2048", "-validity", "2", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
            "-storetype", "PKCS12", "-keystore", keyStorePath.toString(), "-storepass", SECRET, "-noprompt")
            .redirectErrorStream(true).start();
        assertTrue(generate.waitFor(15, TimeUnit.SECONDS));
        assertEquals(new String(generate.getInputStream().readAllBytes(), StandardCharsets.UTF_8), 0, generate.exitValue());
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(keyStorePath)) { store.load(input, SECRET.toCharArray()); }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm(), JDK_TLS);
        keys.init(store, SECRET.toCharArray());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm(), JDK_TLS);
        trust.init(store);
        serverContext = SSLContext.getInstance("TLS", JDK_TLS);
        serverContext.init(keys.getKeyManagers(), null, null);
        SSLContext client = SSLContext.getInstance("TLS", JDK_TLS);
        client.init(null, trust.getTrustManagers(), null);
        clientFactory = client.getSocketFactory();
    }

    @AfterClass public static void restoreTestProviders() {
        if (androidProvider != null) Security.insertProviderAt(androidProvider, androidProviderPosition);
    }

    @Test public void submitsExactlyOneUtf8MessageAndReportsServerAcceptance() throws Exception {
        String subject = "Acentos y 🛰️".repeat(18);
        String body = "Hola, ñ 🙂\n.\nBcc: not-a-header@example.invalid\rúltima línea";
        List<String> received = new ArrayList<>();
        try (Fixture server = new Fixture((input, output) -> {
            plainAuth(input, output);
            envelope(input, output);
            reply(output, "354 Send it");
            String line;
            while ((line = input.readLine()) != null && !line.equals(".")) received.add(line);
            assertEquals(".", line);
            reply(output, "250 queued");
            assertEquals("QUIT", input.readLine());
        })) {
            JSONObject result = submit(server, subject, body, () -> false);
            server.assertFinished();
            assertEquals("accepted", result.getString("status"));
            assertEquals(RECIPIENT, result.getString("recipient"));
            assertTrue(received.contains("Message-ID: " + result.getString("messageId")));
            assertTrue(received.contains("From: <" + USER + ">"));
            assertTrue(received.contains("To: <" + RECIPIENT + ">"));
            assertTrue(received.stream().noneMatch(line -> line.startsWith("Bcc:")));
            Pattern word = Pattern.compile("=\\?UTF-8\\?B\\?([A-Za-z0-9+/=]+)\\?=");
            StringBuilder recovered = new StringBuilder();
            for (String header : received.subList(0, received.indexOf(""))) {
                Matcher matcher = word.matcher(header);
                if (matcher.find()) {
                    assertTrue(header.length() <= 78);
                    recovered.append(new String(Base64.getDecoder().decode(matcher.group(1)), StandardCharsets.UTF_8));
                }
            }
            assertEquals(subject, recovered.toString());
            String encoded = String.join("", received.subList(received.indexOf("") + 1, received.size()));
            assertEquals(body.replace("\n", "\r\n").replace("\rúltima", "\r\núltima"),
                new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8));
        }
    }

    @Test public void rejectsInvalidRecipientsHeadersAndHostsBeforeConnecting() {
        assertThrows(IOException.class, () -> SmtpMailSender.validateMessage("a@b.com, c@d.com", "ok", ""));
        assertThrows(IOException.class, () -> SmtpMailSender.validateMessage(RECIPIENT, "ok\r\nBcc: attack@b.com", ""));
        assertThrows(IOException.class, () -> SmtpMailSender.validateMessage("a..b@example.invalid", "ok", ""));
        assertThrows(IOException.class, () -> SmtpMailSender.validateAccount("https://localhost", 465, USER, SECRET));
        assertThrows(IOException.class, () -> SmtpMailSender.validateAccount("localhost", 65536, USER, SECRET));
        assertThrows(IOException.class, () -> SmtpMailSender.validateAccount("localhost", 465, USER, ""));
    }

    @Test public void rejectsTrustedCertificateForDifferentHostnameBeforeSmtp() throws Exception {
        try (Fixture server = new Fixture((input, output) -> reply(output, "220 fixture"), true)) {
            IOException failure = assertThrows(IOException.class, () -> SmtpMailSender.send(clientFactory, "127.0.0.1",
                server.port(), false, USER, SECRET, RECIPIENT, "test", "test", () -> false));
            assertEquals("Could not establish verified TLS to the SMTP server.", failure.getMessage());
            server.assertFinished();
        }
    }

    @Test public void platformTrustRejectsAnUntrustedServerBeforeSmtp() throws Exception {
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm(), JDK_TLS);
        trust.init((KeyStore) null);
        SSLContext client = SSLContext.getInstance("TLS", JDK_TLS);
        client.init(null, trust.getTrustManagers(), null);
        try (Fixture server = new Fixture((input, output) -> reply(output, "220 fixture"), true)) {
            IOException failure = assertThrows(IOException.class, () -> SmtpMailSender.send(client.getSocketFactory(), "localhost",
                server.port(), false, USER, SECRET, RECIPIENT, "test", "test", () -> false));
            assertEquals("Could not establish verified TLS to the SMTP server.", failure.getMessage());
            server.assertFinished();
        }
    }

    @Test public void startTlsAuthenticatesAndSubmitsOnTheUpgradedSocket() throws Exception {
        String body = "Mensaje de prueba ñ";
        List<String> received = new ArrayList<>();
        try (Fixture server = new Fixture(true, socket -> {
            allowStartTls(socket);
            try (SSLSocket tls = upgradedSocket(socket)) {
                tls.startHandshake();
                BufferedReader input = reader(tls);
                OutputStream output = tls.getOutputStream();
                authenticatePlain(input, output);
                envelope(input, output);
                reply(output, "354 Send it");
                String line;
                while ((line = input.readLine()) != null && !line.equals(".")) received.add(line);
                assertEquals(".", line);
                reply(output, "250 queued");
                assertEquals("QUIT", input.readLine());
            }
        })) {
            JSONObject result = submitStartTls(server, "localhost", body);
            server.assertFinished();
            assertEquals("accepted", result.getString("status"));
            assertEquals(RECIPIENT, result.getString("recipient"));
            assertTrue(received.contains("Message-ID: " + result.getString("messageId")));
            assertEquals(body, decode(String.join("", received.subList(received.indexOf("") + 1, received.size()))));
            server.assertNoSecondConnection();
        }
    }

    @Test public void strippedStartTlsStopsWithoutCredentialsOrRetry() throws Exception {
        try (Fixture server = new Fixture(true, socket -> {
            BufferedReader input = reader(socket);
            OutputStream output = socket.getOutputStream();
            reply(output, "220 fixture");
            assertEquals("EHLO localhost", input.readLine());
            reply(output, "250-fixture", "250 AUTH PLAIN LOGIN");
            assertNull(input.readLine());
        })) {
            assertThrows(IOException.class, () -> submitStartTls(server, "localhost", "must not send"));
            server.assertFinished();
            server.assertNoSecondConnection();
        }
    }

    @Test public void refusedStartTlsStopsWithoutCredentialsOrRetry() throws Exception {
        try (Fixture server = new Fixture(true, socket -> {
            BufferedReader input = reader(socket);
            OutputStream output = socket.getOutputStream();
            expectStartTlsRequest(input, output);
            reply(output, "454 TLS temporarily unavailable");
            assertNull(input.readLine());
        })) {
            assertThrows(IOException.class, () -> submitStartTls(server, "localhost", "must not send"));
            server.assertFinished();
            server.assertNoSecondConnection();
        }
    }

    @Test public void cancellationWhileWaitingForStartTlsClosesWithoutCredentialsOrRetry() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        try (Fixture server = new Fixture(true, socket -> {
            BufferedReader input = reader(socket);
            expectStartTlsRequest(input, socket.getOutputStream());
            cancelled.set(true);
            assertNull(input.readLine());
        })) {
            assertThrows(InterruptedIOException.class, () -> SmtpMailSender.send(clientFactory, "localhost",
                server.port(), true, USER, SECRET, RECIPIENT, "test", "must not send", cancelled::get));
            server.assertFinished();
            server.assertNoSecondConnection();
        }
    }

    @Test public void startTlsRejectsTrustedCertificateForDifferentHostnameBeforeAuth() throws Exception {
        try (Fixture server = new Fixture(true, socket -> {
            allowStartTls(socket);
            try (SSLSocket tls = upgradedSocket(socket)) {
                assertThrows(IOException.class, tls::startHandshake);
            }
        })) {
            IOException failure = assertThrows(IOException.class, () -> submitStartTls(server, "127.0.0.1", "must not send"));
            assertEquals("Could not establish verified TLS to the SMTP server.", failure.getMessage());
            server.assertFinished();
            server.assertNoSecondConnection();
        }
    }

    @Test public void authenticationFailureNeverReturnsServerSuppliedTextOrStartsData() throws Exception {
        try (Fixture server = new Fixture((input, output) -> {
            reply(output, "220 fixture");
            assertEquals("EHLO localhost", input.readLine());
            reply(output, "250-fixture", "250 AUTH LOGIN");
            assertEquals("AUTH LOGIN", input.readLine());
            reply(output, "334");
            assertEquals(USER, decode(input.readLine()));
            reply(output, "334");
            assertEquals(SECRET, decode(input.readLine()));
            reply(output, "535 reflected fixture-only");
            assertNull(input.readLine());
        })) {
            IOException failure = assertThrows(IOException.class, () -> submit(server, "test", "test", () -> false));
            assertEquals("The SMTP server rejected authentication.", failure.getMessage());
            server.assertFinished();
        }
    }

    @Test public void missingFinalAcknowledgementIsIndeterminate() throws Exception {
        try (Fixture server = new Fixture((input, output) -> {
            plainAuth(input, output);
            envelope(input, output);
            reply(output, "354 Send it");
            String line;
            do { line = input.readLine(); } while (line != null && !line.equals("."));
            assertEquals(".", line);
        })) {
            JSONObject result = submit(server, "test", "test", () -> false);
            assertEquals("indeterminate", result.getString("status"));
            server.assertFinished();
        }
    }

    @Test public void explicitFinalRejectionDoesNotReportAcceptance() throws Exception {
        try (Fixture server = new Fixture((input, output) -> {
            plainAuth(input, output);
            envelope(input, output);
            reply(output, "354 Send it");
            String line;
            do { line = input.readLine(); } while (line != null && !line.equals("."));
            assertEquals(".", line);
            reply(output, "451 declined");
        })) {
            IOException failure = assertThrows(IOException.class, () -> submit(server, "test", "test", () -> false));
            assertEquals("The SMTP server declined the message.", failure.getMessage());
            server.assertFinished();
        }
    }

    @Test public void cancellationAfterDataCommandPreventsMessageBody() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        try (Fixture server = new Fixture((input, output) -> {
            plainAuth(input, output);
            envelope(input, output);
            cancelled.set(true);
            reply(output, "354 Send it");
            assertNull(input.readLine());
        })) {
            assertThrows(IOException.class, () -> submit(server, "test", "test", cancelled::get));
            server.assertFinished();
        }
    }

    private static JSONObject submit(Fixture server, String subject, String body, java.util.function.BooleanSupplier cancelled)
            throws IOException {
        return SmtpMailSender.send(clientFactory, "localhost", server.port(), false, USER, SECRET, RECIPIENT,
            subject, body, cancelled);
    }

    private static JSONObject submitStartTls(Fixture server, String host, String body) throws IOException {
        return SmtpMailSender.send(clientFactory, host, server.port(), true, USER, SECRET, RECIPIENT,
            "STARTTLS", body, () -> false);
    }

    private static BufferedReader reader(Socket socket) throws IOException {
        return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
    }

    private static void allowStartTls(Socket socket) throws IOException {
        OutputStream output = socket.getOutputStream();
        expectStartTlsRequest(reader(socket), output);
        reply(output, "220 Ready for TLS");
    }

    private static void expectStartTlsRequest(BufferedReader input, OutputStream output) throws IOException {
        reply(output, "220 fixture");
        assertEquals("EHLO localhost", input.readLine());
        reply(output, "250-fixture", "250-AUTH LOGIN", "250 starttls");
        assertEquals("STARTTLS", input.readLine());
    }

    private static SSLSocket upgradedSocket(Socket socket) throws IOException {
        SSLSocket tls = (SSLSocket) serverContext.getSocketFactory().createSocket(socket, "localhost", socket.getPort(), true);
        tls.setUseClientMode(false);
        return tls;
    }

    private static void plainAuth(BufferedReader input, OutputStream output) throws IOException {
        reply(output, "220 fixture");
        authenticatePlain(input, output);
    }

    private static void authenticatePlain(BufferedReader input, OutputStream output) throws IOException {
        assertEquals("EHLO localhost", input.readLine());
        reply(output, "250-fixture", "250-AUTH PLAIN LOGIN", "250 SIZE 262144");
        assertEquals("AUTH PLAIN", input.readLine());
        reply(output, "334");
        assertEquals("\u0000" + USER + "\u0000" + SECRET, decode(input.readLine()));
        reply(output, "235 authenticated");
    }

    private static void envelope(BufferedReader input, OutputStream output) throws IOException {
        assertEquals("MAIL FROM:<" + USER + ">", input.readLine());
        reply(output, "250 sender");
        assertEquals("RCPT TO:<" + RECIPIENT + ">", input.readLine());
        reply(output, "250 recipient");
        assertEquals("DATA", input.readLine());
    }

    private static void reply(OutputStream output, String... lines) throws IOException {
        output.write((String.join("\r\n", lines) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private static String decode(String line) {
        return new String(Base64.getDecoder().decode(line), StandardCharsets.UTF_8);
    }

    @FunctionalInterface private interface Conversation {
        void run(BufferedReader input, OutputStream output) throws IOException;
    }

    @FunctionalInterface private interface SocketConversation {
        void run(Socket socket) throws IOException;
    }

    private static final class Fixture implements AutoCloseable {
        private final ServerSocket server;
        private final CompletableFuture<Void> completion = new CompletableFuture<>();

        Fixture(Conversation conversation) throws IOException { this(conversation, false); }

        Fixture(Conversation conversation, boolean expectTlsFailure) throws IOException {
            this(false, socket -> {
                try {
                    ((SSLSocket) socket).startHandshake();
                    if (expectTlsFailure) throw new AssertionError("The unexpected hostname completed a handshake.");
                } catch (SSLException | SocketException error) {
                    if (expectTlsFailure) return;
                    throw error;
                }
                conversation.run(reader(socket), socket.getOutputStream());
            });
        }

        Fixture(boolean startTls, SocketConversation conversation) throws IOException {
            server = startTls ? new ServerSocket() : serverContext.getServerSocketFactory().createServerSocket();
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            server.setSoTimeout(10_000);
            Thread thread = new Thread(() -> {
                try (Socket client = server.accept()) {
                    client.setSoTimeout(10_000);
                    conversation.run(client);
                    completion.complete(null);
                } catch (Exception | AssertionError error) {
                    completion.completeExceptionally(error);
                }
            }, "smtp-loopback-fixture");
            thread.setDaemon(true);
            thread.start();
        }

        int port() { return server.getLocalPort(); }

        void assertFinished() throws Exception { completion.get(10, TimeUnit.SECONDS); }

        void assertNoSecondConnection() throws IOException {
            server.setSoTimeout(200);
            assertThrows(SocketTimeoutException.class, () -> {
                try (Socket ignored = server.accept()) { }
            });
        }

        @Override public void close() throws IOException { server.close(); }
    }
}
