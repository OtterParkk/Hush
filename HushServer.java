import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public class HushServer {

    private static final int PORT = 8080;
    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final int MAX_CONTENT_CHARS = 2000;
    private static final int MAX_MESSAGES_PER_POLL = 200;
    private static final int MIN_PASSWORD_CHARS = 8;
    private static final int MAX_PASSWORD_CHARS = 128;
    private static final int PBKDF2_ITERATIONS = 600_000;
    private static final Pattern USERNAME_PATTERN = Pattern.compile("[a-z0-9_]{3,20}");
    private static final String USERNAME_RULES
            = "username must be 3-20 characters: letters, digits, or underscore";

    private static final String DB_URL = System.getenv("HUSH_DB_URL");
    private static final String DB_USER = System.getenv("HUSH_DB_USER");
    private static final String DB_PASSWORD = System.getenv("HUSH_DB_PASSWORD");

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Map<String, String> SESSIONS = new ConcurrentHashMap<>();
    private static final String DUMMY_HASH = hashPassword("dummy-password-for-timing");

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange) throws Exception;
    }

    private static class HttpException extends RuntimeException {

        private static final long serialVersionUID = 1L;
        final int status;

        HttpException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public static void main(String[] args) throws Exception {
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set HUSH_DB_URL, HUSH_DB_USER and HUSH_DB_PASSWORD first.");
            return;
        }
        connect().close();
        System.out.println("Database connection OK.");
        HttpServer server = createServer(PORT);
        server.start();
        System.out.println("Hush server listening on http://127.0.0.1:" + PORT);
    }

    static HttpServer createServer(int port) throws IOException {
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);

        route(server, "/api/username-available", HushServer::handleUsernameAvailable);
        route(server, "/api/register", HushServer::handleRegister);
        route(server, "/api/login", HushServer::handleLogin);
        route(server, "/api/logout", HushServer::handleLogout);
        route(server, "/api/messages", HushServer::handleMessages);

        server.setExecutor(Executors.newFixedThreadPool(16));
        return server;
    }

    private static void route(HttpServer server, String path, Handler handler) {
        server.createContext(path, exchange -> {
            try {
                if (!exchange.getRequestURI().getPath().equals(path)) {
                    send(exchange, 404, "not found");
                } else {
                    handler.handle(exchange);
                }
            } catch (HttpException e) {
                send(exchange, e.status, e.getMessage());
            } catch (IllegalArgumentException e) {
                send(exchange, 400, "bad request");
            } catch (Exception e) {
                e.printStackTrace();
                send(exchange, 500, "internal server error");
            } finally {
                exchange.close();
            }
        });
    }

    private static void handleUsernameAvailable(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "GET");
        Map<String, String> query = parseForm(exchange.getRequestURI().getRawQuery());
        String username = normalizeUsername(query.get("username"));
        if (username == null) {
            throw new HttpException(400, USERNAME_RULES);
        }

        try (Connection conn = connect();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT 1 FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                send(exchange, 200, Boolean.toString(!rs.next()));
            }
        }
    }

    private static void handleRegister(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        Map<String, String> form = parseForm(readBody(exchange));

        String username = normalizeUsername(form.get("username"));
        if (username == null) {
            throw new HttpException(400, USERNAME_RULES);
        }
        String password = form.getOrDefault("password", "");
        if (password.length() < MIN_PASSWORD_CHARS || password.length() > MAX_PASSWORD_CHARS) {
            throw new HttpException(400, "password must be " + MIN_PASSWORD_CHARS + "-"
                    + MAX_PASSWORD_CHARS + " characters");
        }

        String hash = hashPassword(password);
        try (Connection conn = connect();
                PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO users (username, password_hash) VALUES (?, ?)")) {
            ps.setString(1, username);
            ps.setString(2, hash);
            ps.executeUpdate();
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) {
                throw new HttpException(409, "that username is already taken");
            }
            throw e;
        }

        send(exchange, 201, createSession(username));
    }

    private static void handleLogin(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        Map<String, String> form = parseForm(readBody(exchange));

        String username = normalizeUsername(form.get("username"));
        String password = form.getOrDefault("password", "");
        if (username == null || password.length() > MAX_PASSWORD_CHARS) {
            throw new HttpException(401, "invalid username or password");
        }

        String storedHash = null;
        try (Connection conn = connect();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT password_hash FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    storedHash = rs.getString(1);
                }
            }
        }

        boolean matches = verifyPassword(password, storedHash == null ? DUMMY_HASH : storedHash);
        if (storedHash == null || !matches) {
            throw new HttpException(401, "invalid username or password");
        }

        send(exchange, 200, createSession(username));
    }

    private static void handleLogout(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        requireUser(exchange);
        SESSIONS.remove(bearerToken(exchange));
        send(exchange, 204, "");
    }

    private static void handleMessages(HttpExchange exchange) throws Exception {
        switch (exchange.getRequestMethod()) {
            case "GET" ->
                handleFetchMessages(exchange);
            case "POST" ->
                handleSendMessage(exchange);
            default ->
                throw new HttpException(405, "method not allowed");
        }
    }

    private static void handleFetchMessages(HttpExchange exchange) throws Exception {
        String user = requireUser(exchange);
        Map<String, String> query = parseForm(exchange.getRequestURI().getRawQuery());
        long afterId = Math.max(0L, Long.parseLong(query.getOrDefault("after", "0")));

        String sql = "SELECT id, recipient, author, content, created_at FROM messages "
                + "WHERE recipient = ? AND id > ? ORDER BY id LIMIT ?";
        StringBuilder out = new StringBuilder();

        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, user);
            ps.setLong(2, afterId);
            ps.setInt(3, MAX_MESSAGES_PER_POLL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.append(rs.getLong("id")).append('\t')
                            .append(encode(rs.getString("recipient"))).append('\t')
                            .append(encode(rs.getString("author"))).append('\t')
                            .append(rs.getTimestamp("created_at").getTime()).append('\t')
                            .append(encode(rs.getString("content"))).append('\n');
                }
            }
        }

        send(exchange, 200, out.toString());
    }

    private static void handleSendMessage(HttpExchange exchange) throws Exception {
        String author = requireUser(exchange);
        Map<String, String> form = parseForm(readBody(exchange));

        String recipient = normalizeUsername(form.get("recipient"));
        if (recipient == null) {
            throw new HttpException(404, "no such user");
        }
        String content = form.getOrDefault("content", "").trim();
        if (content.isEmpty()) {
            throw new HttpException(400, "message is empty");
        }
        if (content.length() > MAX_CONTENT_CHARS) {
            throw new HttpException(400, "message is longer than " + MAX_CONTENT_CHARS + " characters");
        }

        try (Connection conn = connect();
                PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO messages (recipient, author, content) VALUES (?, ?, ?)")) {
            ps.setString(1, recipient);
            ps.setString(2, author);
            ps.setString(3, content);
            ps.executeUpdate();
        } catch (SQLException e) {
            if ("23503".equals(e.getSQLState())) {
                throw new HttpException(404, "no such user");
            }
            throw e;
        }

        send(exchange, 201, "sent");
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }

    private static String createSession(String username) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        SESSIONS.put(token, username);
        return token;
    }

    private static String bearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            return header.substring("Bearer ".length()).trim();
        }
        return null;
    }

    private static String requireUser(HttpExchange exchange) {
        String token = bearerToken(exchange);
        String user = token == null ? null : SESSIONS.get(token);
        if (user == null) {
            throw new HttpException(401, "not logged in");
        }
        return user;
    }

    private static void requireMethod(HttpExchange exchange, String method) {
        if (!exchange.getRequestMethod().equals(method)) {
            throw new HttpException(405, "method not allowed");
        }
    }

    private static String normalizeUsername(String raw) {
        if (raw == null) {
            return null;
        }
        String name = raw.trim().toLowerCase(Locale.ROOT);
        return USERNAME_PATTERN.matcher(name).matches() ? name : null;
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] data = in.readNBytes(MAX_BODY_BYTES + 1);
            if (data.length > MAX_BODY_BYTES) {
                throw new HttpException(413, "request too large");
            }
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    private static Map<String, String> parseForm(String raw) {
        Map<String, String> result = new HashMap<>();
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) {
                continue;
            }
            result.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return result;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        if (bytes.length == 0) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private static String hashPassword(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] hash = pbkdf2(password, salt, PBKDF2_ITERATIONS);
        Base64.Encoder b64 = Base64.getEncoder();
        return PBKDF2_ITERATIONS + ":" + b64.encodeToString(salt) + ":" + b64.encodeToString(hash);
    }

    private static boolean verifyPassword(String password, String stored) {
        String[] parts = stored.split(":");
        int iterations = Integer.parseInt(parts[0]);
        byte[] salt = Base64.getDecoder().decode(parts[1]);
        byte[] expected = Base64.getDecoder().decode(parts[2]);
        byte[] actual = pbkdf2(password, salt, iterations);
        return MessageDigest.isEqual(expected, actual);
    }

    private static byte[] pbkdf2(String password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        } finally {
            spec.clearPassword();
        }
    }
}