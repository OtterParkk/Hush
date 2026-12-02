
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.concurrent.atomic.AtomicBoolean;



      private static final DateTimeFormatter DATE_FORMATTER
            = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long POLL_INTERVAL_NANOS = 1_000_000_000L;
    private static final Object CONSOLE_LOCK = new Object();

    void main() {
        Scanner scanner = new Scanner(System.in);

        while (true) {
            System.out.println("\n=== Hush ===");
            System.out.println("1. Login");
            System.out.println("2. Create Account");
            System.out.println("3. Quit");

            String choice = scanner.nextLine().trim();
            switch (choice) {
                case "1" ->
                    loginSequence(scanner);
                case "2" ->
                    accountCreationSequence(scanner);
                case "3" -> {
                    return;
                }
                default ->
                    System.out.println("Error: invalid choice");

            }
        }
    }

    void loginSequence(Scanner scanner) {
        System.out.println("\n--- Login ---");

        System.out.print("Username: ");
        String username = scanner.nextLine().trim();

        System.out.print("Password: ");
        String password = scanner.nextLine();

        Server.User user = new Server.User(username, password);
        if (Server.validateUser(user)) {
            System.out.print("Login success");
            runUserSession(scanner, username);
        } else {
            System.out.println("Login failed. Please try again");
        }
    }

    void accountCreationSequence(Scanner scanner) {
        System.out.println("\n--- Account Creation ---");

        System.out.print("Enter a username: ");
        String username = scanner.nextLine().trim();

        if (username.isEmpty()) {
            System.out.println("Username cannot be empty.");
            return;
        }
        if (!Server.isUsernameAvailable(username)) {
            System.out.println("That username is already taken. Please try again.");
            return;
        }
        while (true) {
            System.out.print("Enter password: ");
            String password = scanner.nextLine();

            System.out.print("Confirm password: ");
            String confirmPassword = scanner.nextLine();

            if (!password.equals(confirmPassword)) {
                System.out.println("Passwords do not match. The password process is restarting.\n");
                continue;
            }

            Server.User newUser = new Server.User(username, password);
            if (Server.saveUser(newUser)) {
                System.out.println("Account created successfully! You are now logged in.");
                runUserSession(scanner, username);
                return;
            } else {
                System.out.println("Could not create account due to a connection error.");
                return;
            }
        }
    }

    void runUserSession(Scanner scanner, String username) {
        long lastPrintedMessageId = 0L;

        synchronized (CONSOLE_LOCK) {
            System.out.println("\n=== Hush (User: " + username + ") ===");
            System.out.println("Send a message using: /msg recipient \"message\"");
            System.out.println("/message also works");
            System.out.println("Type /logout to end your session");
            System.out.println("\n--- Messages addressed to you ---");
        }

        ArrayList<Message> existingMessages = Server.loadMessagesFor(username);

        if (existingMessages.isEmpty()) {
            synchronized (CONSOLE_LOCK) {
                System.out.println("No messages found.");
            }
        } else {
            for (Message message : existingMessages) {
                printMessage(message);
                lastPrintedMessageId = Math.max(lastPrintedMessageId, message.getId());
            }
        }

        AtomicBoolean running = new AtomicBoolean(true);

        Thread inputThread = new Thread(() -> {
            while (running.get()) {
                final String line;
                try {
                    if (!scanner.hasNextLine()) {
                        running.set(false);
                        break;
                    }
                    line = scanner.nextLine();
                } catch (IllegalStateException e) {
                    running.set(false);
                    break;
                }

                if (!parseMessageInput(line, username)) {
                    running.set(false);
                    synchronized (CONSOLE_LOCK) {
                        System.out.println("Logging out...");
                    }
                    break;
                }
                // All other input is intentionally ignored.
            }
        }, "hush-input");
        inputThread.start();

        // Schedule poll starts a quarter second apart. Polling is done on this thread,
        // while the input thread remains free to wait for the next console line.
        long nextPoll = System.nanoTime() + POLL_INTERVAL_NANOS;
        while (running.get()) {
            long remainingNanos = nextPoll - System.nanoTime();
            if (remainingNanos > 0L) {
                try {
                    long millis = remainingNanos / 1_000_000L;
                    int nanos = (int) (remainingNanos % 1_000_000L);
                    Thread.sleep(millis, nanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    running.set(false);
                    break;
                }
            }

            if (!running.get()) {
                break;
            }

            List<Message> newMessages = Server.loadNewMessagesFor(username, lastPrintedMessageId);
            for (Message message : newMessages) {
                if (message.getId() > lastPrintedMessageId) {
                    printMessage(message);
                    lastPrintedMessageId = message.getId();
                }
            }

            // Avoid rapid back-to-back catch-up polls if a database call took
            // longer than the polling interval.
            nextPoll += POLL_INTERVAL_NANOS;
            if (nextPoll < System.nanoTime()) {
                nextPoll = System.nanoTime() + POLL_INTERVAL_NANOS;
            }
        }

        try {
            inputThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        synchronized (CONSOLE_LOCK) {
            System.out.println("Farewell!");
        }
    }

    private static void printMessage(Message message) {
        synchronized (CONSOLE_LOCK) {
            System.out.println("----------------------------------------");
            System.out.println("ID: " + message.getId());
            System.out.println("From: " + message.getAuthor());
            System.out.println("Date: " + message.getTimestamp());
            System.out.println("Message: " + message.getContent());
            System.out.println("----------------------------------------");
        }
    }

    private static boolean parseMessageInput(String line, String username) {
        String[] parts = line.trim().split("\\s+", 3);
        switch (parts[0].toLowerCase()) {
            case "/msg", "/message" -> {
                if (parts.length < 3) {
                    System.err.println("Error: missing arguments");
                    return true;
                }
                Server.sendMsg(new Server.SendMsgCommand(username, parts[1], parts[2]));
                return true;
            }
            case "/logout" -> {
                return false;
            }
            default -> {
                System.out.println("Error: unrecognized command \"" + parts[0] + "\"");
                return true;
            }
        }
    }
