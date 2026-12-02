
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;

public class Server {

    public record User(String username, String password) {}

    public record SendMsgCommand(String author, String recipient, String content) {}

    private record Reply(int status, String body) {}

    private static final String BASE_URL = System.getenv()
            .getOrDefault("HUSH_SERVER_URL", "https://desktop.tail22ee8d.ts.net/")
            .replaceAll("/+$", "");

    private static final DateTimeFormatter DISPLAY_FORMAT
            = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static volatile String sessionToken;
    private static volatile boolean pollFailing;

    static boolean validateUser(User user) {
        try {
            Reply reply = call("POST", "/api/login",
                    form("username", user.username(), "password", user.password()));
            if (reply.status() == 200) {
                sessionToken = reply.body().trim();
                return true;
            }
            if (reply.status() != 401) {
                printError(reply);
            }
            return false;
        } catch (IOException e) {
            System.err.println("Error: could not reach the server (" + describe(e) + ")");
            return false;
        }
    }

    static boolean isUsernameAvailable(String username) {
        try {
            Reply reply = call("GET", "/api/username-available?username=" + encode(username), null);
            if (reply.status() == 200) {
                return Boolean.parseBoolean(reply.body().trim());
            }
            printError(reply);
            return false;
        } catch (IOException e) {
            System.err.println("Error: could not reach the server (" + describe(e) + ")");
            return false;
        }
    }

    static boolean saveUser(User user) {
        try {
            Reply reply = call("POST", "/api/register",
                    form("username", user.username(), "password", user.password()));
            if (reply.status() == 201) {
                sessionToken = reply.body().trim();
                return true;
            }
            printError(reply);
            return false;
        } catch (IOException e) {
            System.err.println("Error: could not reach the server (" + describe(e) + ")");
            return false;
        }
    }

    static ArrayList<Message> loadMessagesFor(String username) {
        return fetchMessages(0L);
    }

    static ArrayList<Message> loadNewMessagesFor(String username, long ID) {
        return fetchMessages(ID);
    }

    static boolean sendMsg(SendMsgCommand msg) {
        try {
            Reply reply = call("POST", "/api/messages",
                    form("recipient", msg.recipient(), "content", msg.content()));
            if (reply.status() == 201) {
                return true;
            }
            printError(reply);
            return false;
        } catch (IOException e) {
            System.err.println("Error: could not reach the server (" + describe(e) + ")");
            return false;
        }
    }

    static void logout() {
        if (sessionToken == null) {
            return;
        }
        try {
            call("POST", "/api/logout", "");
        } catch (IOException e) {
            // The session just stays valid on the server until it restarts.
        } finally {
            sessionToken = null;
        }
    }

    private static ArrayList<Message> fetchMessages(long afterId) {
        ArrayList<Message> messages = new ArrayList<>();
        if (sessionToken == null) {
            return messages;
        }

        try {
            Reply reply = call("GET", "/api/messages?after=" + afterId, null);
            if (reply.status() == 401) {
                sessionToken = null;
                System.err.println("Error: your session has expired. Type /logout and log in again.");
                return messages;
            }
            if (reply.status() != 200) {
                reportPollFailure("server returned " + reply.status());
                return messages;
            }
            if (pollFailing) {
                pollFailing = false;
                System.err.println("Reconnected to the server.");
            }
            for (String line : reply.body().lines().toList()) {
                Message message = parseMessage(line);
                if (message != null) {
                    messages.add(message);
                }
            }
        } catch (IOException e) {
            reportPollFailure(describe(e));
        }
        return messages;
    }

    private static Message parseMessage(String line) {
        String[] fields = line.split("\t", -1);
        if (fields.length != 5) {
            return null;
        }
        try {
            long id = Long.parseLong(fields[0]);
            String recipient = decode(fields[1]);
            String author = decode(fields[2]);
            String timestamp = DISPLAY_FORMAT.format(Instant.ofEpochMilli(Long.parseLong(fields[3])));
            String content = decode(fields[4]);
            return new Message(id, recipient, author, timestamp, content);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Reply call(String method, String path, String formBody) throws IOException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(BASE_URL + path))
                .timeout(Duration.ofSeconds(10));

        if (formBody != null) {
            builder.header("Content-Type", "application/x-www-form-urlencoded");
            builder.method(method, HttpRequest.BodyPublishers.ofString(formBody));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }

        String token = sessionToken;
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }

        try {
            HttpResponse<String> response
                    = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return new Reply(response.statusCode(), response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    private static String form(String... keysAndValues) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            if (i > 0) {
                sb.append('&');
            }
            sb.append(encode(keysAndValues[i])).append('=').append(encode(keysAndValues[i + 1]));
        }
        return sb.toString();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static void printError(Reply reply) {
        System.err.println("Error: " + reply.body().trim());
    }

    private static void reportPollFailure(String reason) {
        if (!pollFailing) {
            pollFailing = true;
            System.err.println("Warning: can't reach the server (" + reason + "). Still trying...");
        }
    }

    private static String describe(IOException e) {
        String message = e.getMessage();
        return e.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }
}
