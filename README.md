# Online-Based Parish Records and Emerging Management System for St. Joseph Cathedral Parish In Alaminos City

A classroom web application for the parish office. All initial people and records are fictional. Identity verification is simulated. The locally generated certificates are watermarked demonstration samples.

## Run locally

Install Node.js 24. From this directory, run `npm start` and open http://127.0.0.1:4310/. Local mode uses Node's built-in SQLite database and needs no package installation. Choose **Use staff demo** or **Use administrator demo**. Local changes and backups are stored in the ignored `data` folder. Run `npm test` to verify the core workflow.

## Demo workflow

1. Create a parishioner and an associated Baptism record.
2. Open **Certificate Requests** and create a request. Start processing.
3. Search for the correct record, select it, and save details. Open the sample PDF.
4. Verify the linked record, issue the certificate, and mark it released.
5. Open **Reports** to verify issuance. Administrators can also check **Audit Log**.
6. In **Backups**, create a snapshot. Restoring replaces parishioners, sacramental records, requests, and certificates. It preserves the current accounts and audit history.

## Permissions

| Capability | Parish Staff | Administrator |
| --- | --- | --- |
| Search and update records, process requests, preview and issue sample certificates, view reports | Yes | Yes |
| Delete unlinked profiles and records | | Yes |
| Manage staff, review simulated identity results, view audits, back up and restore records | | Yes |

## Hosted classroom demo

The Render blueprint uses a single Node web service with a Postgres connection. SQLite is the application database. The service saves encrypted SQLite checkpoints to Postgres before acknowledging changes and restores its latest checkpoint on boot. The two starter users are `admin@parish.test` and `staff@parish.test`. Retrieve the initial password from the `PARISH_DEMO_PASSWORD` environment variable in the service owner's Render dashboard. Share actual passwords privately. Shut down or migrate the demo before the free Postgres database expires.

Hosted mode hides the local one-click demo sign-ins. It uses `DATABASE_URL`, `PARISH_DEMO_PASSWORD`, `PARISH_SNAPSHOT_KEY`, and Render's `RENDER_EXTERNAL_URL`. Retain the same snapshot key while a hosted database contains checkpoint data.

## Parish rollout

The built-in PDF generator is in `certificate.mjs`. For each of Baptism, Confirmation, Marriage, and Death, substitute the approved parish certificate format, map the verified record fields, and confirm signatures, numbering, and printable output with the parish. Keep the sample watermark until the office validates the live templates.

Public submission and tracking are disabled. Use fictional data in this build. A real deployment needs approved identity verification, production privacy and retention settings, approved certificate templates, and performance verification with representative records and staff activity.
