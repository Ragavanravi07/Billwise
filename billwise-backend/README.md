# BillWise Backend Microservices

Multi-module Spring Boot 3.3.4 / Spring Cloud 2023.0.3 microservices architecture with Netflix Eureka service discovery, Spring Cloud Gateway, Gemini AI Copilot/Vision extraction, and a Python FastAPI ML invoice classifier.

## Architecture & Default Local Ports
| Service | Directory | Purpose | Default Port |
|---------|-----------|---------|--------------|
| `eureka-server` | `eureka-server/` | Service discovery registry | `8761` |
| `api-gateway` | `api-gateway/` | Edge API gateway (`lb://auth-service`, `lb://invoice-service`) & CORS | `8081` |
| `auth-service` | `auth-service/` | JWT auth, OTP/Google login, RBAC, Merchant onboarding (MySQL / TiDB Cloud) | `8082` |
| `invoice-service` | `invoice-service/` | Purchase & sales invoices, GST deadlines, Gemini AI Copilot & VLM extraction (MongoDB) | `8083` |
| `ml-service` | `ml/` | FastAPI TF-IDF + LogisticRegression category classifier (`/classify`) | `8000` |
| `common-lib` | `common-lib/` | Shared JWT utilities, roles, and exceptions | — |
| `gst-engine` | `gst-engine/` | GST calculation & validation library | — |

## Prerequisites
- JDK 17+
- MySQL 8+ (local or TiDB Cloud Serverless)
- MongoDB 7+ (local or MongoDB Atlas)
- Python 3.10+ with `ml/requirements.txt` installed
- Gemini API key (`GEMINI_API_KEY`)

## Local Development Setup
1. Copy `.env.example` to `.env` inside `billwise-backend/` and set `MYSQL_PASSWORD` and `GEMINI_API_KEY`.
2. Start all local microservices from `billwise-backend/`:
   ```powershell
   .\start-microservices.ps1
   ```
3. Run unit tests:
   ```powershell
   .\mvnw.cmd test
   ```
   (On Windows with Java 21, pass the ByteBuddy agent via `-DargLine=-javaagent:<path-to-byte-buddy-agent.jar>` if Mockito self-attach is blocked.)
4. Or run the full containerized stack locally:
   ```bash
   docker compose up --build
   ```

## Production Deployment (Vercel + Render + MongoDB Atlas + TiDB Cloud)
- **Root Blueprint**: Repository root `render.yaml` builds `eureka-server`, `ml-service`, `auth-service`, `invoice-service`, and `api-gateway` using each service's multi-stage `Dockerfile`.
- **Eureka on Render**: `api-gateway` discovers `auth-service` and `invoice-service` using `lb://auth-service` and `lb://invoice-service` via HTTPS registration (`EUREKA_PREFER_IP=false`, `EUREKA_NON_SECURE_PORT_ENABLED=false`, `EUREKA_SECURE_PORT_ENABLED=true`).
- **Databases**:
  - **TiDB Cloud**: Set `SPRING_DATASOURCE_URL` with TLS (`sslMode=VERIFY_IDENTITY&enabledTLSProtocols=TLSv1.2,TLSv1.3`), `MYSQL_USER`, and `MYSQL_PASSWORD` on `auth-service`.
  - **MongoDB Atlas**: Set `SPRING_DATA_MONGODB_URI` on `invoice-service`.
- **Frontend**: Deploy `billwise-app/` to Vercel (`vercel.json` handles Vite SPA routing) with `VITE_API_BASE=https://<your-api-gateway>.onrender.com/api`.
