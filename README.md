# Online-Based Parish Records and Emerging Management System for St. Joseph Cathedral Parish In Alaminos City

Classroom demo for parish office staff. The backend is Java 21 and SQLite. The frontend is C# using ASP.NET Core and server-rendered Blazor components. The hosted demo encrypts database checkpoints in the existing Render PostgreSQL database. Keep records and documents fictional.

## Run locally

Install Java 21 or later, Maven, and the .NET 10 SDK. From this directory, run these commands.

```powershell
mvn package
java -jar target/parish-backend-1.0.jar
```

In a second terminal in the same directory:

```powershell
dotnet run --project ParishFrontend.csproj
```

Open http://localhost:4310/. Select the local staff or administrator demo and follow the device passkey prompt. Use the localhost address for local passkey enrollment. The separate Java API binds to loopback port 4311. Local data and backup snapshots are kept in the ignored `data` folder.

## Parish office workflows

- **Staff accounts.** Administrator → Users → Add staff account. The administrator checks the staff member’s original photo ID and confirms the check in their account record. The system saves reviewer and date. The account holder changes their temporary password before enrolling a device passkey.
- **Passkeys.** Sign in with your password, then with a device passkey. On first sign-in the device enrolls a passkey. Face ID, Windows Hello, fingerprint, or a device PIN depends on the device. The server stores the public credential and does not receive facial images, fingerprints, or device PINs. The first sign-in after upgrade also requires a fresh passkey for existing demo accounts.
- **Confidential requests.** Start processing, link and save the register record, then verify the requester’s ID, authorization and match to the record. Verification unlocks preview and issuance. Confirm the recipient before release. Keep ID numbers and copies out of notes and attachments.
- **Private documents.** Open the linked sacramental record to upload or download a PDF, JPEG, or PNG. Confirm the confidentiality notice before uploading. Demo uploads are capped at 2 MB per file and 20 MB total. New issued PDFs are saved automatically and carry a sample watermark.
- **Appointments.** The administrator enters the priest’s name, available date and time range in Philippine time. Staff can book or cancel an appointment from the available slots. An active booking reserves the entire slot.
- **Audit and backup.** Verification, file access, and appointment actions are audited. Backup and restore include parish records, verifications, documents, and appointments. The current account and audit records are retained during restore.

## Render

The Docker image runs both applications in the existing service. The Java API binds to loopback. The C# application serves the browser and proxies authenticated data and document requests. Retain the existing Render environment values for `DATABASE_URL`, `PARISH_SNAPSHOT_KEY`, and `PARISH_DEMO_PASSWORD` during migration. The new backend opens the same encrypted checkpoint format and adds the new tables at startup.

The hosted sign-in accounts are `admin@parish.test` and `staff@parish.test`. Find the initial password in the Render service’s Environment settings. The seeded demo accounts are pre-approved for enrollment. Staff created through the application require a separate ID review. After a staff member loses access to their passkey, an administrator can reset their temporary password and revoke the old passkey. Complete a fresh ID review before they re-enroll. Use fictional records and watermarked sample PDFs in this demo.

## User portal

From **Sign up**, submit a clear JPEG or PNG ID image (up to 2 MB) and the name and email for the account. Use a fictional ID image in this classroom demo. The private status page works in the same browser or with the saved tracking key. In **User Verification**, a parish administrator reviews the submitted image and approves or declines it. The status page asks applicants to allow one business day for manual review. Approval makes a one-time setup code available for 72 hours and shows its expiry in Philippine time.

Only administrators can retrieve pending ID images. The application removes the image after a decision and clears expired submissions from the active store. ID submissions are excluded from parish backups. The hosted current checkpoint is encrypted. Use a different process and controls if the parish requires proof that a remote applicant is the person pictured on the uploaded ID.

Open **Sign up** from the staff sign-in page and enter the verified email, setup code, and password. Existing users use their current password to complete the same ID verification process and keep their bookings and requests. On first sign-in, the user sets up a device passkey. Later sign-ins require the password and device passkey.

Users can choose a published appointment slot, see or cancel their own bookings, and submit and track their own certificate requests under **Document Requests**. Staff verify a requester’s identity and authorization before releasing a document.

On a supported phone, select **Scan ID with phone camera** to open the rear camera and prepare a JPEG for review. Applicants can also choose a saved image. The server accepts JPEG or PNG up to 2 MB. The camera captures an image for the existing manual review.

**Notifications** in the user portal show booking confirmations and cancellations, document submissions, and changes to document status. The office feed shows requests, bookings, and cancellations from the user portal. New ID submissions appear only in the administrator’s feed. The unread count refreshes while the signed-in tab is visible. Use **Mark all as read** to clear your count.
