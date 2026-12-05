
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

    private static final int PORT = 8080; //the port the server listens on
    private static final int MAX_BODY_BYTES = 16 * 1024; //largest accepted msg sizse (16kb)
    private static final int MAX_CONTENT_CHARS = 2000; //longest accepted msg (2000 chars)
    private static final int MAX_MESSAGES_PER_POLL = 200; //most messages returned at once by a single poll
    private static final int MIN_PASSWORD_CHARS = 8; //min chars for a password
    private static final int MAX_PASSWORD_CHARS = 128; //stops people from making us has a gigantic password
    private static final int PBKDF2_ITERATIONS = 600_000; //how many times a password gets scrambled when it's hashed (see hashPassword())
    private static final Pattern USERNAME_PATTERN = Pattern.compile("[a-z0-9_]{3,20}"); //valid username characters
    private static final String USERNAME_RULES //hard-coded string explaining username rules
            = "username must be 3-20 characters: letters, digits, or underscore";

    private static final String DB_URL = System.getenv("HUSH_DB_URL"); //the database address
    private static final String DB_USER = System.getenv("HUSH_DB_USER"); //a database admin username
    private static final String DB_PASSWORD = System.getenv("HUSH_DB_PASSWORD"); //matching password to DB username

    private static final SecureRandom RANDOM = new SecureRandom(); //RNG that's better than the regular Java RNG for reasons I don't fully understand. I just know that it's "more" random
    private static final Map<String, String> SESSIONS = new ConcurrentHashMap<>(); //Who is logged in right now. Maps a login token -> the username it belongs to
    private static final String DUMMY_HASH = hashPassword("dummy-password-for-timing"); //A pre-made fake password hash, used by handleLogin() to defeat timing attacks (explained there)

    // A Handler is any method that takes a request and deals with it. I think there's actually a pre-made HttpHandler that I could've used, but I didn't know that at the time
    @FunctionalInterface
    private interface Handler {

        void handle(HttpExchange exchange) throws Exception;
    }

    // An error that is thrown on purpose when the client did something wrong. It carries an HTTP status code and a message
    private static class HttpException extends RuntimeException {

        private static final long serialVersionUID = 1L; // Java boilerplate, mostly. Tells the program that minor, compatible changes are safe to load
        final int status; // The HTTP status code

        HttpException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    // The entrypoint function
    public static void main(String[] args) throws Exception {
        // The program simply refuses if no DB credentials are provided
        if (DB_URL == null || DB_USER == null || DB_PASSWORD == null) {
            System.err.println("Set HUSH_DB_URL, HUSH_DB_USER and HUSH_DB_PASSWORD first.");
            return;
        }
        connect().close(); //Connect to the DB and then immediately close it. If this fails, it's obvious that there's a connection error.
        System.out.println("Database connection OK.");
        HttpServer server = createServer(PORT);
        server.start(); // start() returns immediately; the server keeps running on background threads

        // Tailscale Funnel exposes this server publicly. A request to the https://...ts.net
        // URL travels: internet -> Tailscale relay server (which only sees encrypted data)
        // -> the Tailscale program on my laptop (which decrypts it) -> this server on
        // 127.0.0.1:PORT. Funnel listens on 443 publicly and forwards to PORT locally.
        // In effect, it makes my laptop's localhost reachable by anyone who knows the URL.
        System.out.println("Hush server listening on 127.0.0.1:" + PORT
                + " (public at https://desktop.tail22ee8d.ts.net/ via Tailscale Funnel)");
    }

    // Builds the server and wires earch URL path to the method that handles it
    static HttpServer createServer(int port) throws IOException {
        //loopback is just localhost
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);

        //Routing table. "when a request arrives for THIS path, run THAT message"
        route(server, "/api/username-available", HushServer::handleUsernameAvailable);
        route(server, "/api/register", HushServer::handleRegister);
        route(server, "/api/login", HushServer::handleLogin);
        route(server, "/api/logout", HushServer::handleLogout);
        route(server, "/api/messages", HushServer::handleMessages);

        // Uses 16 threads so that up to 16 requests can be handled at the same time.
        // This is useful because all users interact with the same server, and password hashing is slow on purpose
        // If we only used one thread, one person logging in would make everyone pause everyone else's requests
        // Granted, there have only ever been at most 4 people on line at once, so 16 might be a bit excessive
        server.setExecutor(Executors.newFixedThreadPool(16));
        return server;
    }

    // Handles routing and error handling
    private static void route(HttpServer server, String path, Handler handler) {
        server.createContext(path, exchange -> {
            try {
                // createContext matches by prefix, so "/api/login/extra/stuff"
                // would also arrive here. Insist on an exact match.
                if (!exchange.getRequestURI().getPath().equals(path)) {
                    send(exchange, 404, "not found");
                } else {
                    handler.handle(exchange);
                }
            } catch (HttpException e) {
                // An error we threw deliberately: send its status code and message.
                send(exchange, e.status, e.getMessage());
            } catch (IllegalArgumentException e) {
                // Usually means the client sent some nonsense
                send(exchange, 400, "bad request");
            } catch (Exception e) {
                // Something went wronf on the server side
                // Details are printed to the server console, but not shown to the client
                e.printStackTrace();
                send(exchange, 500, "internal server error");
            } finally {
                // The exchange is always closed, so that it's not just left dangling
                exchange.close();
            }
        });
    }

    // -------------------------------------------------------------------------
    // ENDPOINT: GET /api/username-available?username=alice 
    // Replies "true" if nobody has that name yet, otherwise "false".
    // -------------------------------------------------------------------------
    private static void handleUsernameAvailable(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "GET");
        Map<String, String> query = parseForm(exchange.getRequestURI().getRawQuery());
        String username = normalizeUsername(query.get("username"));
        if (username == null) {
            throw new HttpException(400, USERNAME_RULES);
        }

        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                send(exchange, 200, Boolean.toString(!rs.next()));
            }
        }
    }

    // -------------------------------------------------------------------------
    // ENDPOINT: POST /api/register | body: username=...&password=...
    // Creates an account and logs the new user in straight away.
    // -------------------------------------------------------------------------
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

        // We never store the PW itself, just a one-way scrambled version
        // Hush was, from its conception, intended to be a privacy-first IM platform
        String hash = hashPassword(password);
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO users (username, password_hash) VALUES (?, ?)")) {
            ps.setString(1, username);
            ps.setString(2, hash);
            ps.executeUpdate();
        } catch (SQLException e) {
            // 23505 is the standard SQL error code for "duplicate value in a unique column"
            if ("23505".equals(e.getSQLState())) {
                throw new HttpException(409, "that username is already taken");
            }
            throw e; // some other database problem (becomes a 500)
        }

        // 201 = created. The reply body is the login token
        send(exchange, 201, createSession(username));
    }

// -------------------------------------------------------------------------
// ENDPOINT: POST /api/login | body: username=...&password=...
// Checks the password and, if correct, replies with a fresh login token.
// -------------------------------------------------------------------------
    private static void handleLogin(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        Map<String, String> form = parseForm(readBody(exchange));

        String username = normalizeUsername(form.get("username"));
        String password = form.getOrDefault("password", "");
        if (username == null || password.length() > MAX_PASSWORD_CHARS) {
            throw new HttpException(401, "invalid username or password");
        }

        String storedHash = null;
        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(
                "SELECT password_hash FROM users WHERE username = ?")) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    storedHash = rs.getString(1);
                }
            }
        }

        // TIMING-ATTACK DEFENSE: checking a real password is slow (deliberately)
        // If we skipped the check for unkown usernames, those replies would come
        // back noticeably faster, and an attacker would be able to notice how
        // long it took the server to respond, allowing them to discover which
        // usernames exist. So, for an unknown user, we still do the full slow
        // check against a dummy hash
        // This will never matter; no one is going to try to hack the IM platform
        // that I'm running from my laptop
        // But I think it's cool
        boolean matches = verifyPassword(password, storedHash == null ? DUMMY_HASH : storedHash);
        if (storedHash == null || !matches) {
            throw new HttpException(401, "invalid username or password");
        }

        send(exchange, 200, createSession(username));
    }

    // -------------------------------------------------------------------------
    // ENDPOINT: POST /api/logout | header: Authorization: Bearer <token>
    // Forgets the token, so it can no longer be used.
    // -------------------------------------------------------------------------
    private static void handleLogout(HttpExchange exchange) throws Exception {
        requireMethod(exchange, "POST");
        requireUser(exchange);
        SESSIONS.remove(bearerToken(exchange));
        send(exchange, 204, "");
    }

    // -------------------------------------------------------------------------
    // ENDPOINT: /api/messages
    // One path, two jobs, chosen by the HTTP "method": GET fetches, POST sends.
    // -------------------------------------------------------------------------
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

    // GET /api/messages?after=<id>
    // Returns the logged-in user's incoming messages. A client calls this over
    // and over (polling), passing the highest message ID it has already seen
    // as "after", so each call returns only what is new.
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

    // POST /api/messages | body: recipient=...&content=...
    // Stores a new message from the logged-in user to the named recipient.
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

        try (Connection conn = connect(); PreparedStatement ps = conn.prepareStatement(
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

    // Opens a brand-new connection to the database.
    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD);
    }

    // Creates a login token for a user: a random, unguessable string, remembered in SESSIONS.
    private static String createSession(String username) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        SESSIONS.put(token, username);
        return token;
    }

  // Pulls the token out of the request's "Authorization" header
    private static String bearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            return header.substring("Bearer ".length()).trim();
        }
        return null;
    }

    // Figures out which user is making the request, or rejects it
    // Handlers that need a logged-in user call this
    private static String requireUser(HttpExchange exchange) {
        String token = bearerToken(exchange);
        String user = token == null ? null : SESSIONS.get(token);
        if (user == null) {
            throw new HttpException(401, "not logged in");
        }
        return user;
    }

    // Rejects the request unless it uses the expected HTTP method
    private static void requireMethod(HttpExchange exchange, String method) {
        if (!exchange.getRequestMethod().equals(method)) {
            throw new HttpException(405, "method not allowed");
        }
    }

    // Cleans up a username and checks if its construction is valid
    private static String normalizeUsername(String raw) {
        if (raw == null) {
            return null;
        }
        String name = raw.trim().toLowerCase(Locale.ROOT);
        return USERNAME_PATTERN.matcher(name).matches() ? name : null;
    }

    // Reads the body of a request and refuses anything over the size limit
    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            byte[] data = in.readNBytes(MAX_BODY_BYTES + 1);
            if (data.length > MAX_BODY_BYTES) {
                throw new HttpException(413, "request too large");
            }
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    // Parses form encoded text, such as "username=alice&password=bobismyfriend"
    // into a dictionary: {username: alice -> password: bobismyfriend}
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

    // Basically the opposite of parseForm()
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    // Sends a plain-text reply with the given status code. A status code is the
    // 2xx = success, 4xx = the client made a mistake, 5xx = the server broke.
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

    // -------------------------------------------------------------------------
    // PASSWORD HASHING STUFF
    // -------------------------------------------------------------------------

    // Hashes a new password. The stored result is three parts joined by colons:
    // iterations : salt : hash (the salt and the hash are Base64 text)
    private static String hashPassword(String password) {
        byte[] salt = new byte[16]; // random value, different for every user, mixed in before scrambling
        // results in two users with the same password still getting different hashes,
        // meaning attackers can't just try a list of precomputed hashes until something works
        RANDOM.nextBytes(salt);
        byte[] hash = pbkdf2(password, salt, PBKDF2_ITERATIONS);
        Base64.Encoder b64 = Base64.getEncoder();
        // Storing the iteration count and salt alongside the hash lets verifyPassword() repeat the exact same scramble
        // So it can actually verify passwords
        return PBKDF2_ITERATIONS + ":" + b64.encodeToString(salt) + ":" + b64.encodeToString(hash);
    }

    // checks a password attempt against a stored string in the form "iterations:salt:hash"
    private static boolean verifyPassword(String password, String stored) {
        String[] parts = stored.split(":");
        int iterations = Integer.parseInt(parts[0]);
        byte[] salt = Base64.getDecoder().decode(parts[1]);
        byte[] expected = Base64.getDecoder().decode(parts[2]);
        byte[] actual = pbkdf2(password, salt, iterations);
        return MessageDigest.isEqual(expected, actual);
    }

    // The actual scrambling itself: PBKDF2 using HMAC-SHA256
    // It repeats its internal step n times and produces 256 bits of output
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
