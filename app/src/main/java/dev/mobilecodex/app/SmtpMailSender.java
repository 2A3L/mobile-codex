package dev.mobilecodex.app;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.json.JSONObject;
import static dev.mobilecodex.app.core.Json.obj;

/** One authenticated text message per connection, over verified TLS. */
final class SmtpMailSender {
    private static final int IO_TIMEOUT_MS = 10_000;
    private static final long SEND_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(45);
    private static final String DOMAIN_LABEL = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?";
    private static final Pattern HOST = Pattern.compile(DOMAIN_LABEL + "(?:\\." + DOMAIN_LABEL + ")*");
    private static final String ATOM = "[A-Za-z0-9!#$%&'*+/=?^`{|}~-]+";
    private static final Pattern MAILBOX = Pattern.compile(ATOM + "(?:\\." + ATOM + ")*@" + DOMAIN_LABEL + "(?:\\." + DOMAIN_LABEL + ")+");
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss xx", Locale.US);

    private SmtpMailSender() {}

    static void validateAccount(String host, int port, String username, String credential) throws IOException {
        if (host == null || host.length() > 253 || !HOST.matcher(host).matches() || port < 1 || port > 65535)
            throw new IOException("Enter a valid SMTP hostname and port.");
        if (!mailbox(username)) throw new IOException("Enter a single email address as the SMTP account.");
        if (credential == null || credential.isEmpty() || credential.length() > 1024 || credential.indexOf(0) >= 0)
            throw new IOException("Enter a valid SMTP credential.");
    }

    static void validateMessage(String recipient, String subject, String body) throws IOException {
        if (!mailbox(recipient)) throw new IOException("Enter a single recipient email address.");
        if (subject == null || body == null || subject.length() > 998 || body.length() > 50_000
                || subject.chars().anyMatch(Character::isISOControl) || body.indexOf(0) >= 0)
            throw new IOException("The email subject or body is invalid.");
    }

    private static boolean mailbox(String value) {
        return value != null && value.length() <= 254 && value.indexOf('@') <= 64 && MAILBOX.matcher(value).matches();
    }

    static JSONObject send(String host, int port, boolean startTls, String username, String credential, String recipient,
            String subject, String body, BooleanSupplier cancelled) throws IOException {
        return send((SSLSocketFactory) SSLSocketFactory.getDefault(), host, port, startTls, username, credential,
            recipient, subject, body, cancelled);
    }

    static JSONObject send(SSLSocketFactory factory, String host, int port, boolean startTls, String username, String credential,
            String recipient, String subject, String body, BooleanSupplier cancelled) throws IOException {
        validateAccount(host, port, username, credential);
        validateMessage(recipient, subject, body);
        checkCancelled(cancelled);
        Socket tcp = new Socket();
        SSLSocket tls = null;
        long deadline = System.nanoTime() + SEND_TIMEOUT_NANOS;
        Timer watchdog = new Timer("smtp-send-deadline", true);
        watchdog.schedule(new TimerTask() {
            @Override public void run() {
                if (cancelled.getAsBoolean() || System.nanoTime() - deadline >= 0) {
                    closeQuietly(tcp);
                    cancel();
                }
            }
        }, 200, 200);
        try {
            try {
                tcp.connect(new InetSocketAddress(host, port), IO_TIMEOUT_MS);
                tcp.setSoTimeout(IO_TIMEOUT_MS);
            } catch (IOException error) {
                checkCancelled(cancelled);
                throw new IOException("Could not connect to the SMTP server.");
            }
            if (startTls) {
                // A buffered cleartext reader must not consume bytes belonging to TLS.
                Smtp plain = new Smtp(tcp.getInputStream(), tcp.getOutputStream(), cancelled);
                expect(plain.reply(), 220, "The SMTP server did not accept the connection.");
                Reply hello = plain.exchange("EHLO localhost");
                expect(hello, 250, "The SMTP server rejected EHLO.");
                if (hello.lines().stream().skip(1).noneMatch("STARTTLS"::equalsIgnoreCase))
                    throw new IOException("The SMTP server does not offer STARTTLS.");
                expect(plain.exchange("STARTTLS"), 220, "The SMTP server refused STARTTLS.");
            }
            checkCancelled(cancelled);
            try {
                tls = (SSLSocket) factory.createSocket(tcp, host, port, true);
                SSLParameters parameters = tls.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                parameters.setProtocols(Arrays.stream(parameters.getProtocols())
                    .filter(protocol -> protocol.equals("TLSv1.2") || protocol.equals("TLSv1.3"))
                    .toArray(String[]::new));
                tls.setSSLParameters(parameters);
                tls.setSoTimeout(IO_TIMEOUT_MS);
                tls.startHandshake();
            } catch (SSLException error) {
                checkCancelled(cancelled);
                throw new IOException("Could not establish verified TLS to the SMTP server.");
            } catch (IOException error) {
                checkCancelled(cancelled);
                throw new IOException("Could not connect to the SMTP server.");
            }
            Smtp secure = new Smtp(new BufferedInputStream(tls.getInputStream()), tls.getOutputStream(), cancelled);
            if (!startTls) expect(secure.reply(), 220, "The SMTP server did not accept the connection.");
            return submit(secure, username, credential, recipient, subject, body);
        } finally {
            watchdog.cancel();
            closeQuietly(tls);
            closeQuietly(tcp);
        }
    }

    private static JSONObject submit(Smtp smtp, String username, String credential, String recipient,
            String subject, String body) throws IOException {
        Reply hello = smtp.exchange("EHLO localhost");
        expect(hello, 250, "The SMTP server rejected EHLO.");
        if (hello.supportsAuth("PLAIN")) {
            Reply auth = smtp.exchange("AUTH PLAIN");
            expect(auth, 334, "The SMTP server rejected authentication.");
            expect(smtp.exchange(base64("\u0000" + username + "\u0000" + credential)), 235,
                "The SMTP server rejected authentication.");
        } else if (hello.supportsAuth("LOGIN")) {
            expect(smtp.exchange("AUTH LOGIN"), 334, "The SMTP server rejected authentication.");
            expect(smtp.exchange(base64(username)), 334, "The SMTP server rejected authentication.");
            expect(smtp.exchange(base64(credential)), 235, "The SMTP server rejected authentication.");
        } else {
            throw new IOException("The SMTP server does not offer supported authentication over TLS.");
        }
        expect(smtp.exchange("MAIL FROM:<" + username + ">"), 250, "The SMTP server rejected the sender.");
        Reply to = smtp.exchange("RCPT TO:<" + recipient + ">");
        if (to.code != 251) expect(to, 250, "The SMTP server rejected the recipient.");
        expect(smtp.exchange("DATA"), 354, "The SMTP server rejected the message body.");
        String messageId = "<" + UUID.randomUUID() + "@" + username.substring(username.indexOf('@') + 1) + ">";
        smtp.checkCancellation();
        smtp.write(message(username, recipient, subject, body, messageId));
        smtp.checkCancellation();
        Reply result;
        try {
            smtp.write(".\r\n");
            result = smtp.reply();
        } catch (IOException error) {
            // The server might have queued the message before our connection was lost.
            return obj("status", "indeterminate", "recipient", recipient, "messageId", messageId);
        }
        if (result.code >= 400 && result.code <= 599)
            throw new IOException("The SMTP server declined the message.");
        if (result.code != 250)
            return obj("status", "indeterminate", "recipient", recipient, "messageId", messageId);
        try { smtp.write("QUIT\r\n"); } catch (IOException ignored) {}
        return obj("status", "accepted", "recipient", recipient, "messageId", messageId);
    }

    private static String message(String from, String to, String subject, String body, String messageId) {
        String canonicalBody = body.replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n");
        byte[] subjectBytes = subject.getBytes(StandardCharsets.UTF_8);
        StringBuilder header = new StringBuilder("Subject:");
        for (int offset = 0; offset < subjectBytes.length;) {
            int end = Math.min(offset + 42, subjectBytes.length);
            while (end < subjectBytes.length && (subjectBytes[end] & 0xc0) == 0x80) end--;
            header.append(offset == 0 ? " " : "\r\n ").append("=?UTF-8?B?")
                .append(Base64.getEncoder().encodeToString(Arrays.copyOfRange(subjectBytes, offset, end))).append("?=");
            offset = end;
        }
        String bodyMime = Base64.getMimeEncoder().encodeToString(canonicalBody.getBytes(StandardCharsets.UTF_8));
        return "Date: " + DATE.format(ZonedDateTime.now(ZoneOffset.UTC)) + "\r\n"
            + "Message-ID: " + messageId + "\r\n"
            + "From: <" + from + ">\r\nTo: <" + to + ">\r\n" + header + "\r\n"
            + "MIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\n"
            + "Content-Transfer-Encoding: base64\r\n\r\n" + bodyMime + "\r\n";
    }

    private static void expect(Reply reply, int code, String failure) throws IOException {
        if (reply.code != code) throw new IOException(failure);
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("The email send was cancelled.");
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
    }

    private record Reply(int code, List<String> lines) {
        boolean supportsAuth(String mechanism) {
            for (String line : lines) {
                String normalized = line.toUpperCase(Locale.ROOT);
                if ((normalized.startsWith("AUTH ") || normalized.startsWith("AUTH="))
                        && Arrays.asList(normalized.substring(5).split("\\s+")).contains(mechanism)) return true;
            }
            return false;
        }
    }

    private static final class Smtp {
        private final InputStream input;
        private final OutputStream output;
        private final BooleanSupplier cancelled;

        Smtp(InputStream input, OutputStream output, BooleanSupplier cancelled) {
            this.input = input;
            this.output = output;
            this.cancelled = cancelled;
        }

        void checkCancellation() throws IOException { checkCancelled(cancelled); }

        void write(String value) throws IOException {
            try {
                output.write(value.getBytes(StandardCharsets.US_ASCII));
                output.flush();
            } catch (IOException error) {
                throw new IOException("The SMTP connection closed while sending.");
            }
        }

        Reply exchange(String command) throws IOException {
            checkCancellation();
            write(command + "\r\n");
            return reply();
        }

        Reply reply() throws IOException {
            int code = 0;
            List<String> lines = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                String line = readLine();
                if (line.length() < 3 || line.charAt(0) < '2' || line.charAt(0) > '5'
                        || line.charAt(1) < '0' || line.charAt(1) > '9' || line.charAt(2) < '0' || line.charAt(2) > '9') break;
                int next = Integer.parseInt(line.substring(0, 3));
                if (i == 0) code = next;
                if (next != code) break;
                char separator = line.length() == 3 ? ' ' : line.charAt(3);
                if (separator != '-' && separator != ' ') break;
                lines.add(line.length() > 4 ? line.substring(4) : "");
                if (separator == ' ') return new Reply(code, lines);
            }
            throw new IOException("The SMTP server returned an invalid reply.");
        }

        private String readLine() throws IOException {
            checkCancellation();
            byte[] line = new byte[510];
            int size = 0;
            try {
                for (int ch; (ch = input.read()) != -1;) {
                    if (ch == '\r' && input.read() == '\n') return new String(line, 0, size, StandardCharsets.US_ASCII);
                    if (ch == '\r' || ch == '\n' || size == line.length) break;
                    line[size++] = (byte) ch;
                }
            } catch (IOException error) {
                checkCancellation();
                throw new IOException("The SMTP server stopped responding.");
            }
            checkCancellation();
            throw new IOException("The SMTP server returned an incomplete or oversized reply.");
        }
    }
}
