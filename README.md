# Hospital Management System

A small browser-based hospital management demo built with Java 21 and vanilla HTML, CSS, and JavaScript. It uses the JDK's built-in HTTP server, JDBC, and MySQL for persistent storage.

## Features

- Dashboard with patient, doctor, and appointment totals.
- Patient directory with search, registration, editing, and deletion.
- Doctor directory with specialties and availability, plus editing and safe removal.
- Appointment scheduling and status updates, with prevention of conflicting scheduled time slots.
- Separate patient and administrator sign-in, with role-protected management features.
- Patient self-registration, password-protected accounts, and a private appointment portal.
- Responsive layout for desktop and mobile screens.

## Requirements

- Java 21
- Maven 3.9 or later
- MySQL 8.0.16 or later

## Set up MySQL

Start MySQL, then run the included schema in MySQL Workbench or from the MySQL command-line client. From the project root, open a MySQL session:

```powershell
mysql -u root -p
```

Then execute the schema script at the MySQL prompt:

```sql
SOURCE src/main/resources/db/schema.sql;
```

The script creates the `hospital_management` database and its tables, then inserts the demo patients, doctors, and appointments. It also creates the patient account table used for password-based sign-in. It is safe to run again; existing records are not overwritten. Existing demo patients do not have login accounts; patients create accounts through the sign-up screen.

## Run on Windows

From the project root, set your MySQL credentials in PowerShell and start the server with Maven:

```powershell
$env:HOSPITAL_DB_USER = "root"
$env:HOSPITAL_DB_PASSWORD = "your-mysql-password"
$env:HOSPITAL_ADMIN_EMAIL = "admin@example.com"
$env:HOSPITAL_ADMIN_PASSWORD = "replace-with-a-strong-password"
mvn compile exec:java
```

The admin password must be at least 12 characters. Administrator access is disabled until both `HOSPITAL_ADMIN_EMAIL` and `HOSPITAL_ADMIN_PASSWORD` are configured. Patient passwords are stored as PBKDF2 hashes. Session cookies are HTTP-only and expire after 12 hours; sessions are held in memory and end when the server restarts. When serving behind HTTPS, set `HOSPITAL_COOKIE_SECURE=true` so cookies are marked `Secure`.

The default connection URL is `jdbc:mysql://localhost:3306/hospital_management?serverTimezone=UTC`. Set `HOSPITAL_DB_URL`, `HOSPITAL_DB_USER`, and `HOSPITAL_DB_PASSWORD` to override the connection settings; the default username is `root` and the default password is empty.

Open [http://localhost:8080](http://localhost:8080) in a browser. To use another port, pass the port after `exec:java`, for example `mvn compile exec:java -Dexec.args="9090"`.

Patient, doctor, and appointment data is stored in MySQL and persists when the server stops. Deleting a patient also deletes their appointments. This demo is intended for local learning, not for storing real patient information or production use.

## API

- `POST /api/auth/patient/register` — URL-encoded fields: `name`, `age`, `gender`, `phone`, `condition`, `email`, `password`; creates an account and signs in.
- `POST /api/auth/patient/login` — URL-encoded fields: `email`, `password`.
- `POST /api/auth/admin/login` — URL-encoded fields: `email`, `password`; checks server-configured admin credentials.
- `GET /api/auth/session` and `POST /api/auth/logout` — inspect or end the current session.
- `GET /api/doctors` — public doctor directory.
- `GET /api/patient/appointments` and `POST /api/patient/appointments` — patient-only; the server scopes these appointments to the signed-in patient. POST fields: `doctorId`, `date`, `time`, `reason`.
- Admin-only: `GET /api/dashboard`, `GET /api/patients`, `POST /api/patients`, `PUT /api/patients/{id}`, `DELETE /api/patients/{id}`, `POST /api/doctors`, `PUT /api/doctors/{id}`, `DELETE /api/doctors/{id}`, `GET /api/appointments`, `POST /api/appointments`, and `PUT /api/appointments/{id}/status`.
- Existing URL-encoded fields remain: `POST /api/patients` (`name`, `age`, `gender`, `phone`, `condition`); `POST /api/doctors` (`name`, `specialty`, `availability`); `POST /api/appointments` (`patientId`, `doctorId`, `date`, `time`, `reason`); and appointment status updates (`status`: `scheduled`, `completed`, or `cancelled`).
- Patient and doctor `PUT` endpoints accept the same fields as their corresponding `POST` endpoints. A doctor with existing appointments cannot be deleted; scheduled appointments cannot share the same date and time for a patient or doctor.