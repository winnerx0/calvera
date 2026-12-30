# Calvera

Calvera reviews GitHub pull requests on demand. Sign in with GitHub, connect a repository as a project, and choose an open pull request. Calvera analyzes its diff, saves a summary and findings, and attempts to publish them to GitHub using your GitHub connection. You can ask follow-up questions in Chat.

The backend uses Spring Boot 4, Java 21, Spring Modulith, Spring AI, Flyway, and PostgreSQL with pgvector. Review jobs are stored in PostgreSQL so the worker can resume them after a restart. The frontend uses React 19, Vite, and Tailwind CSS.

## Run locally

You need Java 21, Node.js 20.19+ or 22.12+, Docker Compose, a GitHub OAuth App, and an OpenAI-compatible endpoint that supports chat completions and embeddings.

1. Create a GitHub OAuth App. Set its homepage URL to `http://localhost:5173` and its authorization callback URL to `http://localhost:8080/login/oauth2/code/github`.
2. Create a `.env` file in the repository root.

   ```dotenv
   DB_USERNAME=calvera
   DB_PASSWORD=your_local_password
   GITHUB_CLIENT_ID=your_oauth_client_id
   GITHUB_CLIENT_SECRET=your_oauth_client_secret
   JWT_SECRET_KEY=paste_base64_output_here
   LLM_API_KEY=your_llm_api_key
   LLM_BASE_URL=https://api.openai.com
   FRONTEND_URL=http://localhost:5173
   ```

   Generate the signing key with `openssl rand -base64 32` and paste its output into `JWT_SECRET_KEY`. The Base64 value must decode to at least 32 bytes.

3. Start PostgreSQL and the backend from the repository root.

   ```sh
   docker compose up -d --wait postgres
   set -a
   . ./.env
   set +a
   ./mvnw spring-boot:run
   ```

   To run the backend in Docker instead, use `docker compose up --build`. Compose loads `.env` and starts PostgreSQL and the backend. Start the frontend as shown below.

4. Start the frontend in a second terminal.

   ```sh
   cd frontend
   npm ci
   npm run dev -- --strictPort
   ```

5. Open `http://localhost:5173` and sign in with GitHub. Add a project under **Projects**, choose **Review a PR**, and select an open pull request. The review page updates while analysis and publication are in progress. Use **Chat** to open a conversation about that review.

The Vite dev server uses `http://localhost:8080` as the API base URL by default. For a separately hosted frontend, set `VITE_API_URL` to the public backend URL at build time and set `FRONTEND_URL` to the frontend origin on the backend. Register `/login/oauth2/code/github` on that backend URL in the GitHub OAuth App.

## Repair the legacy Flyway V1 checksum

If startup reports V1 applied as `1327575631` and resolved as `-937014275`, the database used a historical V1 that omitted the webhook table. V3 brings both versions to the same schema. After backing up the database, run the targeted repair as the database migration owner against the same database and schema used by Flyway, then restart the backend. Set `CALVERA_PG_DSN` to a PostgreSQL connection string accepted by `psql`.

```sh
psql "$CALVERA_PG_DSN" -X -v ON_ERROR_STOP=1 -f ops/repair-flyway-v1-checksum.sql
```

The script checks the V1 history entry and updates only the known legacy checksum. Flyway validates the history and applies pending migrations at startup.

## API

| Method | Path | Description |
|--------|------|-------------|
| GET | `/api/github/repos` | List repositories available through the GitHub connection |
| GET | `/api/projects` | List your projects |
| POST | `/api/projects` | Create a project |
| GET | `/api/reviews/pulls?projectId=:id` | List open pull requests for a project |
| POST | `/api/reviews/trigger` | Queue a review with `projectId` and `prNumber` |
| GET | `/api/reviews` | List your reviews, optionally filtered by `projectId` |
| GET | `/api/reviews/:id` | Get a review with analysis and GitHub publication status |
| GET | `/api/reviews/:id/messages` | Get saved chat history |
| GET | `/api/reviews/:id/chat/stream?question=...` | Stream a chat response using server-sent events |
| POST | `/api/reviews/:id/chat` | Send a chat question and receive the complete answer |
| GET | `/api/user/me` | Get the current user |
| POST | `/api/auth/refresh` | Refresh session tokens |
