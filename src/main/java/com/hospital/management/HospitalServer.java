package com.hospital.management;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

public final class HospitalServer {
    private static final Path WEB_ROOT = Path.of("src", "main", "resources", "web").toAbsolutePath().normalize();
    private static final int SESSION_LIFETIME_SECONDS = 12 * 60 * 60;
    private static final int PASSWORD_ITERATIONS = 210_000;
    private static final int PASSWORD_SALT_BYTES = 16;
    private static final int PASSWORD_HASH_BYTES = 32;
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private final HttpServer server;
    private final HospitalStore store;
    private final Map<String, Session> sessions = new HashMap<>();
    private final String adminEmail;
    private final String adminPassword;
    private final boolean secureCookies;

    private HospitalServer(int port) throws IOException, SQLException {
        store = new HospitalStore();
        adminEmail = System.getenv().getOrDefault("HOSPITAL_ADMIN_EMAIL", "").trim().toLowerCase(Locale.ROOT);
        adminPassword = System.getenv().getOrDefault("HOSPITAL_ADMIN_PASSWORD", "");
        secureCookies = Boolean.parseBoolean(System.getenv().getOrDefault("HOSPITAL_COOKIE_SECURE", "false"));
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/api/", this::handleApi);
        server.createContext("/", this::handleStatic);
    }

    public static void main(String[] args) throws IOException, SQLException {
        int port = args.length == 0 ? 8080 : Integer.parseInt(args[0]);
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Port must be between 0 and 65535.");
        }
        HospitalServer app = new HospitalServer(port);
        app.server.start();
        System.out.printf("Hospital Management System running at http://localhost:%d%n", app.server.getAddress().getPort());
    }

    private void handleApi(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                synchronized (store) {
                    handleApiRequest(exchange);
                }
            } catch (ApiException exception) {
                sendJson(exchange, exception.statusCode, errorJson(exception.getMessage()));
            } catch (SQLException exception) {
                System.err.println("Hospital database request failed: " + exception.getMessage());
                sendJson(exchange, 500, errorJson("A database error occurred."));
            } catch (IOException exception) {
                sendJson(exchange, 400, errorJson("Could not read the request body."));
            }
        }
    }

    private void handleApiRequest(HttpExchange exchange) throws IOException, SQLException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if (path.equals("/api/auth/session") && method.equals("GET")) {
            Session session = sessionFor(exchange);
            sendJson(exchange, 200, session == null ? "{\"authenticated\":false}" : session.toJson());
        } else if (path.equals("/api/auth/logout") && method.equals("POST")) {
            logout(exchange);
            sendJson(exchange, 200, "{\"loggedOut\":true}");
        } else if (path.equals("/api/auth/patient/register") && method.equals("POST")) {
            registerPatient(exchange, readForm(exchange));
        } else if (path.equals("/api/auth/patient/login") && method.equals("POST")) {
            loginPatient(exchange, readForm(exchange));
        } else if (path.equals("/api/auth/admin/login") && method.equals("POST")) {
            loginAdmin(exchange, readForm(exchange));
        } else if (path.equals("/api/doctors") && method.equals("GET")) {
            sendJson(exchange, 200, store.doctorsJson());
        } else if (path.equals("/api/patient/appointments") && isPatientRoute(method)) {
            Session session = requireRole(exchange, "patient");
            if (method.equals("GET")) {
                sendJson(exchange, 200, store.patientAppointmentsJson(session.patientId));
            } else {
                sendJson(exchange, 201, store.addPatientAppointment(session.patientId, readForm(exchange)));
            }
        } else if (isAdminRoute(path, method)) {
            requireRole(exchange, "admin");
            handleAdminRoute(exchange, path, method);
        } else {
            sendJson(exchange, 404, errorJson("API route not found."));
        }
    }

    private void handleAdminRoute(HttpExchange exchange, String path, String method) throws IOException, SQLException {
        if (path.equals("/api/dashboard")) {
            sendJson(exchange, 200, store.dashboardJson());
        } else if (path.equals("/api/patients") && method.equals("GET")) {
            sendJson(exchange, 200, store.patientsJson());
        } else if (path.equals("/api/patients") && method.equals("POST")) {
            sendJson(exchange, 201, store.addPatient(readForm(exchange)));
        } else if (path.startsWith("/api/patients/")) {
            int id = parseId(path, "/api/patients/");
            if (method.equals("PUT")) {
                sendJson(exchange, 200, store.updatePatient(id, readForm(exchange)));
            } else {
                sendJson(exchange, 200, store.deletePatient(id));
            }
        } else if (path.equals("/api/doctors")) {
            sendJson(exchange, 201, store.addDoctor(readForm(exchange)));
        } else if (path.startsWith("/api/doctors/")) {
            int id = parseId(path, "/api/doctors/");
            if (method.equals("PUT")) {
                sendJson(exchange, 200, store.updateDoctor(id, readForm(exchange)));
            } else {
                sendJson(exchange, 200, store.deleteDoctor(id));
            }
        } else if (path.equals("/api/appointments") && method.equals("GET")) {
            sendJson(exchange, 200, store.appointmentsJson());
        } else if (path.equals("/api/appointments") && method.equals("POST")) {
            sendJson(exchange, 201, store.addAppointment(readForm(exchange)));
        } else if (path.startsWith("/api/appointments/") && path.endsWith("/status")) {
            String idPart = path.substring("/api/appointments/".length(), path.length() - "/status".length());
            sendJson(exchange, 200, store.updateAppointmentStatus(parseId(idPart, ""), readForm(exchange)));
        }
    }

    private static boolean isPatientRoute(String method) {
        return method.equals("GET") || method.equals("POST");
    }

    private static boolean isAdminRoute(String path, String method) {
        return (path.equals("/api/dashboard") && method.equals("GET"))
                || (path.equals("/api/patients") && (method.equals("GET") || method.equals("POST")))
                || (path.startsWith("/api/patients/") && (method.equals("DELETE") || method.equals("PUT")))
                || (path.equals("/api/doctors") && method.equals("POST"))
                || (path.startsWith("/api/doctors/") && (method.equals("DELETE") || method.equals("PUT")))
                || (path.equals("/api/appointments") && (method.equals("GET") || method.equals("POST")))
                || (path.startsWith("/api/appointments/") && path.endsWith("/status") && method.equals("PUT"));
    }

    private void registerPatient(HttpExchange exchange, Map<String, String> form) throws SQLException, IOException {
        String email = normalizedEmail(form);
        String password = requiredPassword(form);
        Patient patient = store.registerPatient(form, email, passwordHash(password));
        Session session = new Session(randomToken(), "patient", patient.id, patient.name, Instant.now());
        createSession(exchange, session);
        sendJson(exchange, 201, session.toJson());
    }

    private void loginPatient(HttpExchange exchange, Map<String, String> form) throws SQLException, IOException {
        String email = normalizedEmail(form);
        String password = suppliedPassword(form);
        Session session = store.authenticatePatient(email, password);
        if (session == null) {
            throw new ApiException(401, "Email or password is incorrect.");
        }
        createSession(exchange, session);
        sendJson(exchange, 200, session.toJson());
    }

    private void loginAdmin(HttpExchange exchange, Map<String, String> form) throws IOException {
        String email = normalizedEmail(form);
        String password = suppliedPassword(form);
        if (adminEmail.isBlank() || adminPassword.length() < 12
                || !MessageDigest.isEqual(email.getBytes(StandardCharsets.UTF_8), adminEmail.getBytes(StandardCharsets.UTF_8))
                || !MessageDigest.isEqual(password.getBytes(StandardCharsets.UTF_8), adminPassword.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(401, "Administrator sign-in is unavailable or the credentials are incorrect.");
        }
        Session session = new Session(randomToken(), "admin", 0, "Admin Desk", Instant.now());
        createSession(exchange, session);
        sendJson(exchange, 200, session.toJson());
    }

    private String normalizedEmail(Map<String, String> form) {
        String email = required(form, "email", 254).toLowerCase(Locale.ROOT);
        if (!email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) {
            throw new ApiException(400, "Enter a valid email address.");
        }
        return email;
    }

    private static String requiredPassword(Map<String, String> form) {
        String password = suppliedPassword(form);
        if (password.length() < 12) {
            throw new ApiException(400, "Password must be at least 12 characters.");
        }
        return password;
    }

    private static String suppliedPassword(Map<String, String> form) {
        String password = form.getOrDefault("password", "");
        if (password.isBlank()) {
            throw new ApiException(400, "password is required.");
        }
        if (password.length() > 128) {
            throw new ApiException(400, "password must be no more than 128 characters.");
        }
        return password;
    }

    private static String passwordHash(String password) {
        byte[] salt = new byte[PASSWORD_SALT_BYTES];
        SECURE_RANDOM.nextBytes(salt);
        byte[] hash = derivePasswordHash(password.toCharArray(), salt, PASSWORD_ITERATIONS);
        return "pbkdf2$" + PASSWORD_ITERATIONS + "$" + Base64.getEncoder().encodeToString(salt)
                + "$" + Base64.getEncoder().encodeToString(hash);
    }

    private static boolean verifyPassword(String password, String encoded) {
        try {
            String[] parts = encoded.split("\\$", -1);
            if (parts.length != 4 || !parts[0].equals("pbkdf2")) {
                return false;
            }
            int iterations = Integer.parseInt(parts[1]);
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] expected = Base64.getDecoder().decode(parts[3]);
            if (iterations < 1 || iterations > 1_000_000 || salt.length < 8 || expected.length < 16) {
                return false;
            }
            return MessageDigest.isEqual(expected, derivePasswordHash(password.toCharArray(), salt, iterations));
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private static byte[] derivePasswordHash(char[] password, byte[] salt, int iterations) {
        PBEKeySpec specification = new PBEKeySpec(password, salt, iterations, PASSWORD_HASH_BYTES * 8);
        java.util.Arrays.fill(password, '\0');
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(specification).getEncoded();
        } catch (java.security.NoSuchAlgorithmException | InvalidKeySpecException exception) {
            throw new IllegalStateException("Password hashing is unavailable.", exception);
        } finally {
            specification.clearPassword();
        }
    }

    private static String randomToken() {
        byte[] token = new byte[32];
        SECURE_RANDOM.nextBytes(token);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }

    private void createSession(HttpExchange exchange, Session session) {
        sessions.put(session.token, session);
        String cookie = "HOSPITAL_SESSION=" + session.token + "; Path=/; HttpOnly; SameSite=Strict; Max-Age="
                + SESSION_LIFETIME_SECONDS + (secureCookies ? "; Secure" : "");
        exchange.getResponseHeaders().add("Set-Cookie", cookie);
    }

    private Session sessionFor(HttpExchange exchange) {
        String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookieHeader == null) {
            return null;
        }
        for (String cookie : cookieHeader.split(";")) {
            String[] part = cookie.trim().split("=", 2);
            if (part.length == 2 && part[0].equals("HOSPITAL_SESSION")) {
                Session session = sessions.get(part[1]);
                if (session == null) {
                    return null;
                }
                if (session.createdAt.plusSeconds(SESSION_LIFETIME_SECONDS).isBefore(Instant.now())) {
                    sessions.remove(session.token);
                    return null;
                }
                return session;
            }
        }
        return null;
    }

    private Session requireRole(HttpExchange exchange, String role) {
        Session session = sessionFor(exchange);
        if (session == null || !session.role.equals(role)) {
            throw new ApiException(401, "Please sign in to access this resource.");
        }
        return session;
    }

    private void logout(HttpExchange exchange) {
        Session session = sessionFor(exchange);
        if (session != null) {
            sessions.remove(session.token);
        }
        String cookie = "HOSPITAL_SESSION=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0"
                + (secureCookies ? "; Secure" : "");
        exchange.getResponseHeaders().add("Set-Cookie", cookie);
    }

    private static String required(Map<String, String> form, String field, int maxLength) {
        String value = form.getOrDefault(field, "").trim();
        if (value.isEmpty()) {
            throw new ApiException(400, field + " is required.");
        }
        if (value.length() > maxLength) {
            throw new ApiException(400, field + " must be no more than " + maxLength + " characters.");
        }
        return value;
    }

    private void handleStatic(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!exchange.getRequestMethod().equals("GET")) {
                sendText(exchange, 405, "Method not allowed.", "text/plain; charset=utf-8");
                return;
            }
            String requestPath = exchange.getRequestURI().getPath();
            String relativePath = requestPath.equals("/") ? "index.html" : requestPath.substring(1);
            Path file = WEB_ROOT.resolve(relativePath).normalize();
            if (!file.startsWith(WEB_ROOT) || !Files.isRegularFile(file)) {
                sendText(exchange, 404, "Not found.", "text/plain; charset=utf-8");
                return;
            }
            String contentType = switch (file.getFileName().toString().toLowerCase(Locale.ROOT)) {
                case "index.html" -> "text/html; charset=utf-8";
                case "app.js" -> "text/javascript; charset=utf-8";
                case "styles.css" -> "text/css; charset=utf-8";
                default -> "application/octet-stream";
            };
            byte[] body = Files.readAllBytes(file);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static int parseId(String path, String prefix) {
        String value = path.substring(prefix.length());
        if (value.isBlank() || value.contains("/")) {
            throw new ApiException(400, "Invalid record ID.");
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            throw new ApiException(400, "Invalid record ID.");
        }
    }

    private static Map<String, String> readForm(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(65_537);
        if (body.length > 65_536) {
            throw new ApiException(413, "Request body is too large.");
        }
        Map<String, String> fields = new LinkedHashMap<>();
        String form = new String(body, StandardCharsets.UTF_8);
        for (String pair : form.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int separator = pair.indexOf('=');
            String key = separator < 0 ? pair : pair.substring(0, separator);
            String value = separator < 0 ? "" : pair.substring(separator + 1);
            fields.put(URLDecoder.decode(key, StandardCharsets.UTF_8), URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return fields;
    }

    private static String errorJson(String message) {
        return "{\"error\":" + jsonString(message) + "}";
    }

    private static String jsonString(String value) {
        StringBuilder escaped = new StringBuilder("\"");
        for (char character : value.toCharArray()) {
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (character < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.append('"').toString();
    }

    private static void sendJson(HttpExchange exchange, int statusCode, String json) throws IOException {
        sendText(exchange, statusCode, json, "application/json; charset=utf-8");
    }

    private static void sendText(HttpExchange exchange, int statusCode, String text, String contentType) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(statusCode, body.length);
        exchange.getResponseBody().write(body);
    }

    private static final class HospitalStore {
        private static final String APPOINTMENT_QUERY = "SELECT a.id, a.patient_id, p.name AS patient_name, "
                + "a.doctor_id, d.name AS doctor_name, a.appointment_date, a.appointment_time, a.reason, a.status "
                + "FROM appointments a JOIN patients p ON p.id = a.patient_id "
                + "JOIN doctors d ON d.id = a.doctor_id";
        private final String jdbcUrl;
        private final String databaseUser;
        private final String databasePassword;

        private HospitalStore() throws SQLException {
            jdbcUrl = System.getenv().getOrDefault("HOSPITAL_DB_URL",
                    "jdbc:mysql://127.0.0.1:3306/hospital_management?serverTimezone=UTC");
            databaseUser = System.getenv().getOrDefault("HOSPITAL_DB_USER", "root");
            databasePassword = System.getenv().getOrDefault("HOSPITAL_DB_PASSWORD", "Khushi@");
            if (jdbcUrl.isBlank() || databaseUser.isBlank()) {
                throw new IllegalArgumentException("HOSPITAL_DB_URL and HOSPITAL_DB_USER must not be empty.");
            }
            try (Connection connection = connection()) {
                if (!connection.isValid(2)) {
                    throw new SQLException("The database connection could not be validated.");
                }
            }
        }

        private Connection connection() throws SQLException {
            return DriverManager.getConnection(jdbcUrl, databaseUser, databasePassword);
        }

        private String dashboardJson() throws SQLException {
            String sql = "SELECT (SELECT COUNT(*) FROM patients), (SELECT COUNT(*) FROM doctors), "
                    + "(SELECT COUNT(*) FROM appointments), "
                    + "(SELECT COUNT(*) FROM appointments WHERE status = 'scheduled' AND "
                    + "(appointment_date > CURRENT_DATE OR (appointment_date = CURRENT_DATE AND appointment_time >= CURRENT_TIME)))";
            try (Connection connection = connection(); Statement statement = connection.createStatement();
                 ResultSet results = statement.executeQuery(sql)) {
                results.next();
                return "{\"patients\":" + results.getInt(1) + ",\"doctors\":" + results.getInt(2)
                        + ",\"appointments\":" + results.getInt(3) + ",\"upcoming\":" + results.getInt(4) + "}";
            }
        }

        private String patientsJson() throws SQLException {
            String sql = "SELECT id, name, age, gender, phone, medical_condition FROM patients ORDER BY id";
            try (Connection connection = connection(); Statement statement = connection.createStatement();
                 ResultSet results = statement.executeQuery(sql)) {
                StringBuilder json = new StringBuilder("[");
                while (results.next()) {
                    if (json.length() > 1) {
                        json.append(',');
                    }
                    json.append(new Patient(results.getInt("id"), results.getString("name"), results.getInt("age"),
                            results.getString("gender"), results.getString("phone"),
                            results.getString("medical_condition")).toJson());
                }
                return json.append(']').toString();
            }
        }

        private String doctorsJson() throws SQLException {
            String sql = "SELECT id, name, specialty, availability FROM doctors ORDER BY id";
            try (Connection connection = connection(); Statement statement = connection.createStatement();
                 ResultSet results = statement.executeQuery(sql)) {
                StringBuilder json = new StringBuilder("[");
                while (results.next()) {
                    if (json.length() > 1) {
                        json.append(',');
                    }
                    json.append(new Doctor(results.getInt("id"), results.getString("name"),
                            results.getString("specialty"), results.getString("availability")).toJson());
                }
                return json.append(']').toString();
            }
        }

        private String addDoctor(Map<String, String> form) throws SQLException {
            String name = required(form, "name", 100);
            String specialty = required(form, "specialty", 100);
            String availability = required(form, "availability", 80);
            String sql = "INSERT INTO doctors (name, specialty, availability) VALUES (?, ?, ?)";
            try (Connection connection = connection();
                 PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, name);
                statement.setString(2, specialty);
                statement.setString(3, availability);
                statement.executeUpdate();
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("The database did not return the new doctor ID.");
                    }
                    return new Doctor(keys.getInt(1), name, specialty, availability).toJson();
                }
            }
        }

        private String updateDoctor(int id, Map<String, String> form) throws SQLException {
            String name = required(form, "name", 100);
            String specialty = required(form, "specialty", 100);
            String availability = required(form, "availability", 80);
            String sql = "UPDATE doctors SET name = ?, specialty = ?, availability = ? WHERE id = ?";
            try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, name);
                statement.setString(2, specialty);
                statement.setString(3, availability);
                statement.setInt(4, id);
                if (statement.executeUpdate() == 0 && !recordExists(connection, "doctors", id)) {
                    throw new ApiException(404, "Doctor not found.");
                }
                return new Doctor(id, name, specialty, availability).toJson();
            }
        }

        private String deleteDoctor(int id) throws SQLException {
            try (Connection connection = connection();
                 PreparedStatement statement = connection.prepareStatement("DELETE FROM doctors WHERE id = ?")) {
                statement.setInt(1, id);
                if (statement.executeUpdate() == 0) {
                    throw new ApiException(404, "Doctor not found.");
                }
                return "{\"deleted\":true}";
            } catch (SQLException exception) {
                if (exception.getErrorCode() == 1451) {
                    throw new ApiException(409, "This doctor has appointments and cannot be removed.");
                }
                throw exception;
            }
        }

        private Patient registerPatient(Map<String, String> form, String email, String encodedPassword) throws SQLException {
            Patient patient = patientFromForm(form);
            try (Connection connection = connection()) {
                connection.setAutoCommit(false);
                try {
                    int patientId;
                    String patientSql = "INSERT INTO patients (name, age, gender, phone, medical_condition) VALUES (?, ?, ?, ?, ?)";
                    try (PreparedStatement statement = connection.prepareStatement(patientSql, Statement.RETURN_GENERATED_KEYS)) {
                        statement.setString(1, patient.name);
                        statement.setInt(2, patient.age);
                        statement.setString(3, patient.gender);
                        statement.setString(4, patient.phone);
                        statement.setString(5, patient.condition);
                        statement.executeUpdate();
                        try (ResultSet keys = statement.getGeneratedKeys()) {
                            if (!keys.next()) {
                                throw new SQLException("The database did not return the new patient ID.");
                            }
                            patientId = keys.getInt(1);
                        }
                    }
                    try (PreparedStatement statement = connection.prepareStatement(
                            "INSERT INTO patient_accounts (patient_id, email, password_hash) VALUES (?, ?, ?)")) {
                        statement.setInt(1, patientId);
                        statement.setString(2, email);
                        statement.setString(3, encodedPassword);
                        statement.executeUpdate();
                    }
                    connection.commit();
                    return new Patient(patientId, patient.name, patient.age, patient.gender, patient.phone, patient.condition);
                } catch (SQLException exception) {
                    connection.rollback();
                    if (exception.getErrorCode() == 1062) {
                        throw new ApiException(409, "An account with this email address already exists.");
                    }
                    throw exception;
                }
            }
        }

        private Session authenticatePatient(String email, String password) throws SQLException {
            String sql = "SELECT p.id, p.name, a.password_hash FROM patient_accounts a "
                    + "JOIN patients p ON p.id = a.patient_id WHERE a.email = ?";
            try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, email);
                try (ResultSet results = statement.executeQuery()) {
                    if (!results.next() || !verifyPassword(password, results.getString("password_hash"))) {
                        return null;
                    }
                    return new Session(randomToken(), "patient", results.getInt("id"), results.getString("name"), Instant.now());
                }
            }
        }

        private String patientAppointmentsJson(int patientId) throws SQLException {
            String sql = APPOINTMENT_QUERY + " WHERE a.patient_id = ? ORDER BY a.appointment_date, a.appointment_time, a.id";
            try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, patientId);
                try (ResultSet results = statement.executeQuery()) {
                    StringBuilder json = new StringBuilder("[");
                    while (results.next()) {
                        if (json.length() > 1) {
                            json.append(',');
                        }
                        json.append(readAppointment(results).toJson());
                    }
                    return json.append(']').toString();
                }
            }
        }

        private String appointmentsJson() throws SQLException {
            try (Connection connection = connection(); Statement statement = connection.createStatement();
                 ResultSet results = statement.executeQuery(APPOINTMENT_QUERY + " ORDER BY a.appointment_date, a.appointment_time, a.id")) {
                StringBuilder json = new StringBuilder("[");
                while (results.next()) {
                    if (json.length() > 1) {
                        json.append(',');
                    }
                    json.append(readAppointment(results).toJson());
                }
                return json.append(']').toString();
            }
        }

        private String addPatient(Map<String, String> form) throws SQLException {
            Patient patient = patientFromForm(form);
            String sql = "INSERT INTO patients (name, age, gender, phone, medical_condition) VALUES (?, ?, ?, ?, ?)";
            try (Connection connection = connection();
                 PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                statement.setString(1, patient.name);
                statement.setInt(2, patient.age);
                statement.setString(3, patient.gender);
                statement.setString(4, patient.phone);
                statement.setString(5, patient.condition);
                statement.executeUpdate();
                try (ResultSet keys = statement.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new SQLException("The database did not return the new patient ID.");
                    }
                    return new Patient(keys.getInt(1), patient.name, patient.age, patient.gender,
                            patient.phone, patient.condition).toJson();
                }
            }
        }

        private String updatePatient(int id, Map<String, String> form) throws SQLException {
            Patient patient = patientFromForm(form);
            String sql = "UPDATE patients SET name = ?, age = ?, gender = ?, phone = ?, medical_condition = ? WHERE id = ?";
            try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, patient.name);
                statement.setInt(2, patient.age);
                statement.setString(3, patient.gender);
                statement.setString(4, patient.phone);
                statement.setString(5, patient.condition);
                statement.setInt(6, id);
                if (statement.executeUpdate() == 0 && !recordExists(connection, "patients", id)) {
                    throw new ApiException(404, "Patient not found.");
                }
                return new Patient(id, patient.name, patient.age, patient.gender, patient.phone, patient.condition).toJson();
            }
        }

        private static Patient patientFromForm(Map<String, String> form) {
            String name = required(form, "name", 100);
            int age;
            try {
                age = Integer.parseInt(required(form, "age", 3));
            } catch (NumberFormatException exception) {
                throw new ApiException(400, "Age must be a whole number.");
            }
            if (age < 0 || age > 130) {
                throw new ApiException(400, "Age must be between 0 and 130.");
            }
            return new Patient(0, name, age, required(form, "gender", 30), required(form, "phone", 40),
                    required(form, "condition", 120));
        }

        private String deletePatient(int id) throws SQLException {
            try (Connection connection = connection();
                 PreparedStatement statement = connection.prepareStatement("DELETE FROM patients WHERE id = ?")) {
                statement.setInt(1, id);
                if (statement.executeUpdate() == 0) {
                    throw new ApiException(404, "Patient not found.");
                }
                return "{\"deleted\":true}";
            }
        }

        private String addAppointment(Map<String, String> form) throws SQLException {
            int patientId = positiveId(form, "patientId");
            return addAppointment(patientId, form);
        }

        private String addPatientAppointment(int patientId, Map<String, String> form) throws SQLException {
            return addAppointment(patientId, form);
        }

        private String addAppointment(int patientId, Map<String, String> form) throws SQLException {
            int doctorId = positiveId(form, "doctorId");
            String date = required(form, "date", 10);
            String time = required(form, "time", 5);
            LocalDate appointmentDate;
            LocalTime appointmentTime;
            try {
                appointmentDate = LocalDate.parse(date);
                if (appointmentDate.isBefore(LocalDate.now())) {
                    throw new ApiException(400, "Appointment date cannot be in the past.");
                }
                appointmentTime = LocalTime.parse(time);
            } catch (DateTimeParseException exception) {
                throw new ApiException(400, "Enter a valid appointment date and time.");
            }
            String reason = required(form, "reason", 160);
            try (Connection connection = connection()) {
                String patientName = lookupName(connection, "patients", patientId, "Select an existing patient.");
                String doctorName = lookupName(connection, "doctors", doctorId, "Select an existing doctor.");
                if (hasAppointmentConflict(connection, patientId, doctorId, appointmentDate, appointmentTime, 0)) {
                    throw new ApiException(409, "The patient or doctor already has a scheduled appointment at that time.");
                }
                String sql = "INSERT INTO appointments (patient_id, doctor_id, appointment_date, appointment_time, reason, status) "
                        + "VALUES (?, ?, ?, ?, ?, 'scheduled')";
                try (PreparedStatement statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                    statement.setInt(1, patientId);
                    statement.setInt(2, doctorId);
                    statement.setDate(3, java.sql.Date.valueOf(appointmentDate));
                    statement.setTime(4, java.sql.Time.valueOf(appointmentTime));
                    statement.setString(5, reason);
                    statement.executeUpdate();
                    try (ResultSet keys = statement.getGeneratedKeys()) {
                        if (!keys.next()) {
                            throw new SQLException("The database did not return the new appointment ID.");
                        }
                        return new Appointment(keys.getInt(1), patientId, patientName, doctorId, doctorName,
                                date, appointmentTime.toString(), reason, "scheduled").toJson();
                    }
                }
            }
        }

        private static boolean hasAppointmentConflict(Connection connection, int patientId, int doctorId,
                                                      LocalDate date, LocalTime time, int exceptAppointmentId) throws SQLException {
            String sql = "SELECT COUNT(*) FROM appointments WHERE appointment_date = ? AND appointment_time = ? "
                    + "AND status = 'scheduled' AND (patient_id = ? OR doctor_id = ?) AND id <> ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setDate(1, java.sql.Date.valueOf(date));
                statement.setTime(2, java.sql.Time.valueOf(time));
                statement.setInt(3, patientId);
                statement.setInt(4, doctorId);
                statement.setInt(5, exceptAppointmentId);
                try (ResultSet results = statement.executeQuery()) {
                    results.next();
                    return results.getInt(1) > 0;
                }
            }
        }

        private String updateAppointmentStatus(int id, Map<String, String> form) throws SQLException {
            String status = required(form, "status", 20).toLowerCase(Locale.ROOT);
            if (!List.of("scheduled", "completed", "cancelled").contains(status)) {
                throw new ApiException(400, "Status must be scheduled, completed, or cancelled.");
            }
            try (Connection connection = connection()) {
                Appointment appointment = appointmentById(connection, id);
                if (status.equals("scheduled") && hasAppointmentConflict(connection, appointment.patientId,
                        appointment.doctorId, LocalDate.parse(appointment.date), LocalTime.parse(appointment.time), id)) {
                    throw new ApiException(409, "The patient or doctor already has a scheduled appointment at that time.");
                }
                try (PreparedStatement statement = connection.prepareStatement("UPDATE appointments SET status = ? WHERE id = ?")) {
                    statement.setString(1, status);
                    statement.setInt(2, id);
                    statement.executeUpdate();
                    return appointmentById(connection, id).toJson();
                }
            }
        }

        private static String lookupName(Connection connection, String table, int id, String errorMessage) throws SQLException {
            String sql = "SELECT name FROM " + table + " WHERE id = ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);
                try (ResultSet results = statement.executeQuery()) {
                    if (!results.next()) {
                        throw new ApiException(400, errorMessage);
                    }
                    return results.getString("name");
                }
            }
        }

        private static boolean recordExists(Connection connection, String table, int id) throws SQLException {
            String sql = "SELECT 1 FROM " + table + " WHERE id = ?";
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setInt(1, id);
                try (ResultSet results = statement.executeQuery()) {
                    return results.next();
                }
            }
        }

        private static Appointment appointmentById(Connection connection, int id) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(APPOINTMENT_QUERY + " WHERE a.id = ?")) {
                statement.setInt(1, id);
                try (ResultSet results = statement.executeQuery()) {
                    if (!results.next()) {
                        throw new ApiException(404, "Appointment not found.");
                    }
                    return readAppointment(results);
                }
            }
        }

        private static Appointment readAppointment(ResultSet results) throws SQLException {
            return new Appointment(results.getInt("id"), results.getInt("patient_id"),
                    results.getString("patient_name"), results.getInt("doctor_id"), results.getString("doctor_name"),
                    results.getDate("appointment_date").toLocalDate().toString(),
                    results.getTime("appointment_time").toLocalTime().toString(), results.getString("reason"),
                    results.getString("status"));
        }

        private static int positiveId(Map<String, String> form, String field) {
            try {
                int id = Integer.parseInt(required(form, field, 10));
                if (id > 0) {
                    return id;
                }
            } catch (NumberFormatException ignored) {
                // Use the same validation message for missing and malformed IDs.
            }
            throw new ApiException(400, "Select a valid " + (field.equals("patientId") ? "patient." : "doctor."));
        }

        private static String required(Map<String, String> form, String field, int maxLength) {
            String value = form.getOrDefault(field, "").trim();
            if (value.isEmpty()) {
                throw new ApiException(400, field + " is required.");
            }
            if (value.length() > maxLength) {
                throw new ApiException(400, field + " must be no more than " + maxLength + " characters.");
            }
            return value;
        }
    }

    private record Session(String token, String role, int patientId, String name, Instant createdAt) {
        private String toJson() {
            return "{\"authenticated\":true,\"role\":" + jsonString(role) + ",\"name\":"
                    + jsonString(name) + "}";
        }
    }

    private record Patient(int id, String name, int age, String gender, String phone, String condition) {
        private String toJson() {
            return "{\"id\":" + id + ",\"name\":" + jsonString(name) + ",\"age\":" + age
                    + ",\"gender\":" + jsonString(gender) + ",\"phone\":" + jsonString(phone)
                    + ",\"condition\":" + jsonString(condition) + "}";
        }
    }

    private record Doctor(int id, String name, String specialty, String availability) {
        private String toJson() {
            return "{\"id\":" + id + ",\"name\":" + jsonString(name) + ",\"specialty\":"
                    + jsonString(specialty) + ",\"availability\":" + jsonString(availability) + "}";
        }
    }

    private record Appointment(int id, int patientId, String patientName, int doctorId, String doctorName,
                               String date, String time, String reason, String status) {
        private String toJson() {
            return "{\"id\":" + id + ",\"patientId\":" + patientId + ",\"patientName\":"
                    + jsonString(patientName) + ",\"doctorId\":" + doctorId + ",\"doctorName\":"
                    + jsonString(doctorName) + ",\"date\":" + jsonString(date) + ",\"time\":"
                    + jsonString(time) + ",\"reason\":" + jsonString(reason) + ",\"status\":"
                    + jsonString(status) + "}";
        }
    }

    private static final class ApiException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int statusCode;

        private ApiException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
    }
}