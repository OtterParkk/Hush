import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class LoginServer {

    public static void main(String[] args) throws IOException {

        // make sure db tables exist
        DatabaseOperations.initTables();

        // create the server on port 8080
        HttpServer server = HttpServer.create(new InetSocketAddress(8080), 0);

        // display login page
        server.createContext("/", exchange -> {

            String file = "frontend/login.html";

            if (exchange.getRequestURI().getPath().equals("/style.css")) {
                file = "frontend/style.css";
            }

            byte[] page = Files.readAllBytes(Path.of(file));

            if (file.endsWith(".css")) {
                exchange.getResponseHeaders().set("Content-Type", "text/css");
            } else {
                exchange.getResponseHeaders().set("Content-Type", "text/html");
            }

            exchange.sendResponseHeaders(200, page.length);
            exchange.getResponseBody().write(page);
            exchange.close();
        });

        // handle login requests
        server.createContext("/login", exchange -> {

            if (!exchange.getRequestMethod().equals("POST")) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }

            // read info by login form
            String data = new String(
                exchange.getRequestBody().readAllBytes(),
                StandardCharsets.UTF_8
            );

            // get user and pw
            String username = getValue(data, "username");
            String password = getValue(data, "password");

            String response;
            int status;

            if (username.isEmpty() || password.isEmpty()) {
                response = "Please enter both a username and password.";
                status = 400;
            } else {
                User user = DatabaseOperations.authenticate(username, password);
                
                if (user != null){
                   response = "Login successful.";
                   status = 200;
                } else {
                   response = "Invalid user or password.";
                   status = 401;
                }
            }

            // send result back to browser
            byte[] result = response.getBytes(StandardCharsets.UTF_8);

            exchange.sendResponseHeaders(status, result.length);
            exchange.getResponseBody().write(result);
            exchange.close();
        });

        // start server
        server.start();

        System.out.println("Server running at http://localhost:8080");
    }

    // find spec value in login form data
    public static String getValue(String data, String name) {

        String[] fields = data.split("&");

        for (String field : fields) {

            String[] parts = field.split("=", 2);

            if (parts.length == 2 && parts[0].equals(name)) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }

        return "";
    }
}
