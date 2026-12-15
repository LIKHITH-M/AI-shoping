# Email Setup & Configuration Guide

Order confirmation emails are sent asynchronously by [EmailNotificationConsumer.java](backend/src/main/java/com/likhith/ecomproj/service/EmailNotificationConsumer.java) via the **Resend HTTP API** ([ResendEmailService.java](backend/src/main/java/com/likhith/ecomproj/service/ResendEmailService.java), HTTPS Port `443`). This avoids outbound SMTP port blocks on cloud free tiers such as Render.

> **Important:**
> - Order emails only dispatch when **Kafka is enabled** (`KAFKA_ENABLED=true`) and an order triggers `OutboxPublisher` → `order-events`.
> - Legacy Gmail SMTP (`JavaMailSender`) in `application.properties` (Port `465` SSL) is reserved strictly for the diagnostic endpoint `GET /api/test/send-email?to=...` (`ADMIN` role).

---

## 📧 Primary Setup: Resend HTTP API (`ResendEmailService`)

Configure these variables in your local `.env` (gitignored) or cloud host environment (never commit API keys to `application.properties`):

| Variable | Purpose | Default / Example |
|---|---|---|
| `RESEND_API_KEY` | API key from [resend.com](https://resend.com) | *(required to deliver emails)* |
| `RESEND_FROM_EMAIL` | Verified sender address | `onboarding@resend.dev` |
| `RESEND_TEST_RECIPIENT` | Fallback recipient on Resend free testing domain | `your_verified_owner_email@example.com` |

> **Resend Testing Domain Behavior:** On `onboarding@resend.dev`, Resend only delivers to your verified Resend account email unless you verify a custom domain. `ResendEmailService` automatically falls back to `RESEND_TEST_RECIPIENT` in non-domain testing setups.

---

## 🛠️ Legacy Diagnostic Setup: Gmail SMTP (`/api/test/send-email`)

If you want to test the admin-only `/api/test/send-email` diagnostic route:

1. Enable **2-Step Verification** on your Google Account and generate a **16-character App Password** at [myaccount.google.com/apppasswords](https://myaccount.google.com/apppasswords).
2. Pass credentials via environment variables (do **not** hardcode into `application.properties`):
   ```powershell
   $env:SPRING_MAIL_USERNAME="your_email@gmail.com"
   $env:SPRING_MAIL_PASSWORD="your_16_char_app_password"
   ```
   *(Configured in [application.properties](backend/src/main/resources/application.properties) via `SPRING_MAIL_HOST=smtp.gmail.com`, `SPRING_MAIL_PORT=465`.)*

---

## ❓ Troubleshooting

| Issue | Cause | Fix |
|---|---|---|
| No email sent after checkout | `KAFKA_ENABLED=false` | Start `--profile kafka` and set `KAFKA_ENABLED=true` in `.env` |
| Resend `403` / validation error on recipient | Using `onboarding@resend.dev` for an unverified recipient | Verify a domain on Resend or set `RESEND_TEST_RECIPIENT` to your Resend owner email |
| `535 5.7.8 Authentication Failed` on `/api/test/send-email` | Regular password instead of App Password | Use a 16-char Google App Password via `SPRING_MAIL_PASSWORD` |
