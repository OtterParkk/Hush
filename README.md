# Hush

A lightweight, three-tier, terminal-based instant messaging application built in pure Java. Just download a single `.jar` file, create an account, and send messages across machines with zero local database setup.

## Features

* **No-Setup Client:** Hush is packaged as a standalone `.jar`, with no external third-party dependencies on the client side.
* **Real-Time Polling:** A multi-threaded TUI separates console input from background incremental message polling, allowing incoming messages to be displayed as they arrive in real time.
* **Three-Tier Architecture:** Clean separation between the TUI client, an HTTP backend, and a cloud-hosted PostgreSQL database.
* **Security First:**
  * Passwords are hashed using **PBKDF2-HMAC-SHA256**.
  * Authenticated sessions are managed via `Bearer` tokens.
  * Parameterized SQL queries should prevent SQL injection.

## Architecture

```text
┌─────────────────────┐        HTTPS (REST)        ┌──────────────────────────┐         JDBC / SQL         ┌─────────────────────┐
│   Hush TUI Client   │ ─────────────────────────► │  Tailscale Funnel +      │ ─────────────────────────► │   Neon PostgreSQL   │
│   (hush-client.jar) │ ◄───────────────────────── │  HushServer (127.0.0.1)  │ ◄───────────────────────── │   (Cloud Database)  │
└─────────────────────┘                            └──────────────────────────┘                            └─────────────────────┘
```

* **Tier 1 — Client (`Main.java`, `Server.java`, `Message.java`):** Command-line interface which simply interacts with a server.
* **Tier 2 — Server (`HushServer.java`):** A multi-threaded HTTP server that handles data validation, authentication, session tokens, database operations, and more.
* **Tier 3 — Database (Neon PostgreSQL):** Stores `users` (`username`, `password_hash`) and `messages` (`id`, `recipient`, `author`, `content`, `created_at`).

---

## Quick Start (Running the Client)

### Prerequisites
* **Java 25+**

### Run from Releases
1. Download the latest `hush-client.jar` from the **Releases** tab.
2. Run it in your terminal:
   ```bash
   java -jar hush-client.jar
   ```
3. Choose **2. Create Account** (usernames must be 3–20 lowercase letters, digits, or underscores; passwords must be 8–128 characters) or **1. Login**.

*(Optional: To point the client at a custom or local server instance, set the `HUSH_SERVER_URL` environment variable before running—otherwise it connects to the hosted server by default.)*

---

## In-App Commands

Once logged in, use the following commands in your terminal:

| Command | Alias | Description |
| :--- | :--- | :--- |
| `/msg <username> <message>` | `/message` | Send a direct message to another registered user. |
| `/logout` | — | End your current session and return to the main menu. |

**Example:**
```text
/msg alice Hey, are you ready for the demo?
```

---

## Self-Hosting the Server (For Developers)

### Prerequisites
* **Java 25+**
* **PostgreSQL JDBC Driver** (`postgresql-*.jar`) on the classpath
* A **Neon** (or standard PostgreSQL) database with `users` and `messages` tables initialized
* **Tailscale** (optional, for exposing `localhost:8080` over public HTTPS)

### Database Schema
```sql
CREATE TABLE users (
    username VARCHAR(20) PRIMARY KEY,
    password_hash TEXT NOT NULL
);

CREATE TABLE messages (
    id BIGSERIAL PRIMARY KEY,
    recipient VARCHAR(20) NOT NULL REFERENCES users(username),
    author VARCHAR(20) NOT NULL REFERENCES users(username),
    content VARCHAR(2000) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
```

### Environment Variables
Set the requisite environment variables in your server terminal session:

```bash
export HUSH_DB_URL="jdbc:postgresql://<your-neon-host>/<dbname>?sslmode=require"
export HUSH_DB_USER="<your-db-user>"
export HUSH_DB_PASSWORD="<your-db-password>"
```

### Start the Server & Tunnel
1. Compile and run `HushServer` with the PostgreSQL JDBC driver on the classpath:
   ```bash
   javac HushServer.java
   java -cp .:postgresql.jar HushServer
   ```
   *(On Windows, replace `:` with `;` in the `-cp` flag.)*
2. Expose port `8080` publicly via Tailscale Funnel:
   ```bash
   tailscale funnel 8080
   ```

---

## HTTP API Reference

| Method | Endpoint | Auth | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/api/username-available?username=...` | None | Returns `true` if the username is valid and available. |
| `POST` | `/api/register` | None | Creates a new user and returns a session token (`201`). |
| `POST` | `/api/login` | None | Authenticates credentials and returns a session token (`200`). |
| `POST` | `/api/logout` | `Bearer` | Invalidates the active session token (`204`). |
| `GET` | `/api/messages?after=<id>` | `Bearer` | Fetches up to 200 messages addressed to the user after `<id>`. |
| `POST` | `/api/messages` | `Bearer` | Sends a new message to a valid recipient (`201`). |
