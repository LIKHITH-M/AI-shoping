# E-Commerce + AI Shopping Frontend (React 18 + Vite 5)

Single-page application providing **Traditional Shopping** (`/`), **AI Shopping with Voice Input** (`/ai-shop`), **Database Cart & Razorpay Checkout** (`/cart`), and **Admin Catalog Management** (`/admin/*` with dynamic category-specific attributes).

## Key Routes

- `/login` — Public login & registration
- `/` — Traditional catalog browsing, category filters, keyword search
- `/product/:id` — Product detail view merging live pricing/stock with MongoDB specs & SeaweedFS media
- `/cart` — Database-backed cart + Razorpay / dev manual checkout
- `/ai-shop` — Conversational AI shopping, Groq Whisper voice capture, comparison matrix, budget bundle optimizer, and explicit cart confirmations
- `/admin/*`, `/add_product`, `/product/update/:id` — Admin CRUD panels with `CategoryAttributesEditor`

## Commands

```powershell
# Development server (requires VITE_API_URL in root .env or frontend/.env, default http://localhost:8081/api)
npm install
npm run dev

# Production build
npm run build

# Playwright E2E tests (frontend/e2e/checkout.spec.js)
npx playwright test
```
