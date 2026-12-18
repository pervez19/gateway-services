# Gateway Services

The gateway is the **only door** into the system. Every request from a browser or app goes to the gateway
on port `8080`. The gateway checks the request, then forwards it to the right service.

This document explains:

1. [The big picture](#1-the-big-picture)
2. [The journey of one request](#2-the-journey-of-one-request)
3. [Routes: which URL goes to which service](#3-routes-which-url-goes-to-which-service)
4. [The security system (3 checks)](#4-the-security-system-3-checks)
5. [Examples you can run](#5-examples-you-can-run)
6. [Error responses](#6-error-responses)
7. [Load balancing and failures](#7-load-balancing-and-failures)
8. [What is stored in Redis](#8-what-is-stored-in-redis)
9. [Settings](#9-settings)
10. [Where the code is](#10-where-the-code-is)
11. [Known limits](#11-known-limits)

---

## 1. The big picture

```
                                 +----------------------------------+
  +-------------+   HTTP         |        GATEWAY  :8080            |
  |   Client    | -------------> |                                  |
  | browser/app |                |  1. Rate limit      (Redis)      |
  +-------------+ <------------- |  2. API key check   (Redis)      |
                    response     |  3. JWT check       (Redis)      |
                                 |  4. Pick a service instance      |
                                 +----------------------------------+
                                       |                    |
                     /api/v1/auth/**   |                    |  /api/v1/products/**
                     /api/v1/users/**  |                    |
                     ...               v                    v
                     +--------------------------+   +--------------------------+
                     | authentication-services  |   |     product-services     |
                     |          :8081           |   |          :8091           |
                     +--------------------------+   +--------------------------+

  Helpers:
    Redis          :6379   rate-limit counters, API keys, revoked tokens
    discovery      :8761   (Eureka) "where is authentication-services running right now?"
    config-server  :8888   gives the gateway its settings (gateway-services.yml)
```

The gateway does **not** contain business logic. It only:

- **checks** the request (rate limit, API key, JWT),
- **routes** it to the right service,
- **load-balances** between running copies of that service,
- **answers CORS** for browsers.

---

## 2. The journey of one request

Example: the browser calls `GET /api/v1/users/me`.

```
 Client
   |
   |  GET /api/v1/users/me
   |  gatewayKey: 343C-ED0B-4137-B27E
   |  Authorization: Bearer eyJhbGciOiJSUzI1NiJ9...
   v
+--------------------------------------------------------------------------------------+
| GATEWAY                                                                              |
|                                                                                      |
|  (0) CORS (CorsConfig)  Browser "preflight" (OPTIONS)? -> answered here, stops here. |
|       |                                                                              |
|       v                                                                              |
|  (1) Find route    /api/v1/users/** -> route "EE44BAD9-..." -> authentication-services|
|       |           (no route matches -> 404)                                          |
|       v                                                                              |
|  (2) RateLimitFilter    too many requests from this IP this minute?    -> 429        |
|       |                                                                              |
|       v                                                                              |
|  (3) ApiKeyFilter       is "gatewayKey" valid for THIS service?        -> 401        |
|       |                                                                              |
|       v                                                                              |
|  (4) AuthenticationFilter                                                            |
|        - remove fake identity headers sent by the client                             |
|        - public endpoint (signin, signup...)? -> skip the token check                |
|        - otherwise: token present, signed by auth service, not expired,              |
|          is an access token, not revoked?                              -> 401        |
|        - add headers:  email: alice@example.com                                      |
|                        authorities: [USER]                                           |
|       |                                                                              |
|       v                                                                              |
|  (5) Remove "Origin" header (CORS is the gateway's job, not the service's)           |
|       |                                                                              |
|       v                                                                              |
|  (6) Load balancer: ask Eureka for running instances of authentication-services,     |
|      pick the next one (round robin). Failed GET? retry up to 2 times.  -> 503       |
+--------------------------------------------------------------------------------------+
   |
   v
 authentication-services :8081   (checks the JWT AGAIN itself, then runs the code)
   |
   v
 response goes back through the gateway to the client
```

**Rule of thumb:** each step can stop the request. A request only reaches a service if it passed
**all** checks. Cheap checks run first, so a flood of bad requests costs as little as possible.

| Order | Step | Stops with |
|---|---|---|
| 0 | CORS preflight | 200 (allowed origin) / 403 (unknown origin) |
| 1 | Route matching | 404 |
| 2 | Rate limit | 429 |
| 3 | API key | 401 |
| 4 | JWT | 401 |
| 6 | Forward to service | service's own answer, or 503 if no instance is up |

---

## 3. Routes: which URL goes to which service

Defined in [GatewayRouteConfiguration.java](src/main/java/com/mycompany/gatewayservices/route/GatewayRouteConfiguration.java).

| Route id (= "service key") | URL paths | Goes to (Eureka name) |
|---|---|---|
| `EE44BAD9-A3DA-46FA-B4E0-7DE7C2681ABF` (`AUTHENTICATION_SERVICE_KEY`) | `/api/v1/auth/**`, `/api/v1/users/**`, `/api/v1/roles/**`, `/api/v1/permissions/**`, `/api/v1/account-details/**` | `lb://authentication-services` |
| `424C481A-DA17-4908-85B1-6740E7808B0D` (`PRODUCT_SERVICE_KEY`) | `/api/v1/products/**` | `lb://product-services` |
| `7B1E5C2A-3F94-4D6B-9A0E-52C8D1F6A3B7` (`PARTNER_ORGANIZATION_SERVICE_KEY`) | `/api/v1/partners/**`, `/api/v1/projects/**`, `/api/v1/partner-projects/**`, `/api/v1/partner-dashboard/**`, `/api/v1/audit-logs/**` | `lb://partner-organization-services` |

- `lb://` means "ask Eureka where this service runs, then load-balance".
- The **route id is also the name used by the API key check**: an API key lists the route ids it may call.
- Every route gets the same filters: `AuthenticationFilter`, remove `Origin` header, `retry(2)`.
- Routes are written by hand on purpose. Eureka's "auto routes" are **off**, because they would skip the JWT check.

---

## 4. The security system (3 checks)

```
         request
            |
   +--------v---------+
   |  1. RATE LIMIT   |  "Are you sending too much?"          by client IP
   +--------+---------+
            |
   +--------v---------+
   |  2. API KEY      |  "Is this APP allowed here?"          header  gatewayKey
   +--------+---------+
            |
   +--------v---------+
   |  3. JWT          |  "Which USER are you? Still valid?"   header  Authorization: Bearer ...
   +--------+---------+
            |
         service
```

Think of it like a building:

- **Rate limit** = the guard who stops a crowd pushing through the door.
- **API key** = your company badge: it says which floors (services) your company may enter.
- **JWT** = your personal ID card: it says who you are and what you may do.

### 4.1 Rate limit — `RateLimitFilter`

File: [RateLimitFilter.java](src/main/java/com/mycompany/gatewayservices/filter/RateLimitFilter.java) — runs **first**.

```
  request from 10.0.0.5 to /api/v1/auth/signin   at 10:15:42
        |
        v
  key = "rate:/api/v1/auth/signin:10.0.0.5:<minute number>"
        |
        v
  Redis:  INCR key   (key expires after 60 s)
        |
        +--> count <= limit  -> continue
        |
        +--> count  > limit  -> 429 Too Many Requests
                                Retry-After: 18   (seconds until the next minute starts)
```

| Endpoints | Limit per IP per minute | Why |
|---|---|---|
| `/api/v1/auth/signin`, `signup`, `refresh-token`, `forgot-password`, `forgot-password/confirm`, `reset-password` | **10** (`authRequestsPerMinute`) | attackers guess passwords here |
| everything else | **100** (`requestsPerMinute`) | normal use |

- Each strict endpoint has its **own** counter. All other endpoints share **one** counter (`rate:all:...`).
- The counter is in Redis, so **all gateway copies share it**: running 3 gateways does not give 3x the limit.
- **Redis down → requests are let through.** A Redis problem must not take the whole API down.
- Client IP: by default the **TCP connection address**. A client-sent `X-Forwarded-For` header is
  ignored, because anyone can write any IP in it. Behind a load balancer, set `trustedProxyCount: 1`
  (see [Settings](#9-settings)).

### 4.2 API key — `ApiKeyFilter`

File: [ApiKeyFilter.java](src/main/java/com/mycompany/gatewayservices/filter/ApiKeyFilter.java) — runs **second**.

The API key identifies the **client application** (your web app, mobile app...), not the user.

```
  request:  GET /api/v1/users/me      header  gatewayKey: 343C-ED0B-4137-B27E
                    |
                    v
  route matched:  EE44BAD9-... (authentication-services)
                    |
                    v
  Redis hash "apiKeys", field "343C-ED0B-4137-B27E":
       { "key": "343C-ED0B-4137-B27E",
         "services": [ "EE44BAD9-A3DA-46FA-B4E0-7DE7C2681ABF" ] }
                    |
                    v
  "EE44BAD9-..." in services?   yes -> continue
                                no  -> 401 "You cannot consume this service. Please check your api key."
```

Keys created at startup by
[GatewayServicesApplication.java](src/main/java/com/mycompany/gatewayservices/GatewayServicesApplication.java)
(these two default keys are rewritten at every start; other keys in the hash are left alone):

| API key | Allowed services |
|---|---|
| `343C-ED0B-4137-B27E` | authentication-services (`/auth`, `/users`, `/roles`, `/permissions`, `/account-details`) and partner-organization-service (`/partners`, `/projects`, `/partner-projects`, `/partner-dashboard`, `/audit-logs`) � used by the web frontend |
| `FA48-EF0C-427E-8CCF` | product-services (`/products`) |

> Each key allows **one** service, so a client calling both services must send the matching key for each call.
> To give one key access to both, put both route ids in its `services` list.

- Applies to **every** request, including sign-in and sign-up.
- Missing header, unknown key, or key not allowed for this route → **401**.

### 4.3 JWT — `AuthenticationFilter`

File: [AuthenticationFilter.java](src/main/java/com/mycompany/gatewayservices/filter/AuthenticationFilter.java) — runs **third** (attached to each route).

The JWT identifies the **user**. It is created by authentication-services when the user signs in.

**Where the token comes from:**

```
 Client                         Gateway                     authentication-services
   |  POST /api/v1/auth/signin     |                                  |
   |  gatewayKey + email/password  |  public endpoint: no JWT needed  |
   |------------------------------>|--------------------------------->|  check password
   |                               |                                  |  sign token with PRIVATE key
   |   { accessToken, refreshToken }                                  |
   |<------------------------------|<---------------------------------|
```

**What the gateway checks on every other call:**

```
  1. Remove headers "email", "username", "authorities" sent by the client
     (only the gateway may set them -> nobody can pretend to be another user)
            |
            v
  2. Public endpoint?  (RouterValidator.openApiEndpoints, exact path match)
       /api/v1/auth/signin, /signup, /refresh-token, /forgot-password, /forgot-password/confirm
       yes -> forward without checking a token
            |
            no
            v
  3. "Authorization" header present?               no -> 401 "Authorization header is missing in request."
            v
  4. Starts with "Bearer "?                        no -> 401 "Authorization header is invalid."
            v
  5. JwtTokenService.parseAccessToken(token)
       - signature valid with auth service's PUBLIC key (RS256)?
       - not expired?
       - token_type is not "refresh"?               no -> 401
            v
  6. TokenRevocationService.isRevoked(claims)  (Redis)
       - "jwt:revoked:<token id>" exists?           (user logged out)
       - "jwt:revoked-before:<email>" >= issued-at?  (log out everywhere / user deleted)
                                                    yes -> 401 "Token has been revoked."
            v
  7. Add headers for the service:
       email:       alice@example.com     (token "sub")
       authorities: [USER]                (token "authorities")
            v
       forward
```

**Why a public key?** The auth service signs tokens with its **private** key. The gateway only has the
**public** key: it can *check* tokens but can never *create* them. Even if the gateway were hacked,
nobody could make fake tokens with it.

**Access token vs refresh token:** the access token (1 hour) is sent on every call. The refresh token
(2 hours) is only for `/api/v1/auth/refresh-token`, to get a new access token. Sending a refresh token
as an access token → 401.

**Defence in depth:** the services check the JWT signature again themselves, so calling a service
directly (skipping the gateway) does not skip authentication.

---

## 5. Examples you can run

Sign in (public endpoint: API key needed, no token):

```bash
curl -X POST http://localhost:8080/api/v1/auth/signin \
  -H "gatewayKey: 343C-ED0B-4137-B27E" \
  -H "Content-Type: application/json" \
  -d '{"email":"alice@example.com","password":"secret"}'
```

Call a secured endpoint (API key + token):

```bash
curl http://localhost:8080/api/v1/users/me \
  -H "gatewayKey: 343C-ED0B-4137-B27E" \
  -H "Authorization: Bearer <accessToken from sign-in>"
```

Call products (note: the **product** key):

```bash
curl http://localhost:8080/api/v1/products \
  -H "gatewayKey: FA48-EF0C-427E-8CCF" \
  -H "Authorization: Bearer <accessToken>"
```

What happens when something is wrong:

| You send | You get |
|---|---|
| no `gatewayKey` | 401 api key message |
| product key to `/api/v1/users/me` | 401 api key message |
| right key, no `Authorization` on `/users/me` | 401 "Authorization header is missing in request." |
| `Authorization: Token abc` | 401 "Authorization header is invalid." |
| expired or fake token | 401 "Authorization header is invalid." |
| token after logout | 401 "Token has been revoked." |
| 11 sign-ins in one minute | 429 + `Retry-After` |
| service not running | 503 |

---

## 6. Error responses

Every error from the gateway has the same JSON shape
([GatewayErrorAttributes.java](src/main/java/com/mycompany/gatewayservices/errorAttribute/GatewayErrorAttributes.java)):

```json
{
  "status": 401,
  "message": "401 UNAUTHORIZED \"Authorization header is missing in request.\"",
  "method": "GET",
  "path": "/api/v1/users/me",
  "requestId": "3f2a9c1b-12"
}
```

`requestId` helps you find the matching line in the gateway logs.

---

## 7. Load balancing and failures

```
                         Eureka :8761
                  "authentication-services is at:"
                   - localhost:8081   (UP)
                   - localhost:8082   (UP)
                            ^
                            | every 5 s (cached 5 s)
                            |
  request --> Gateway --> load balancer --> round robin: 8081, 8082, 8081, 8082 ...
```

- Start more copies of a service → they register in Eureka → the gateway uses them within ~10 seconds.
- `retry(2)`: if a **GET** fails because an instance just died, the gateway tries another one (up to 2 more times).
  POST/PUT/DELETE are **not** retried (they might run twice).
- No instance reachable → **503**.
- Timeouts: 2 s to connect, 10 s to get a response.

---

## 8. What is stored in Redis

| Key | Type | Written by | Read by | Meaning |
|---|---|---|---|---|
| `apiKeys` | hash | gateway (at startup) | ApiKeyFilter | api key → allowed route ids |
| `rate:<path or all>:<ip>:<minute>` | string (counter, 60 s TTL) | RateLimitFilter | RateLimitFilter | requests this minute |
| `jwt:revoked:<token id>` | string | authentication-services (logout) | AuthenticationFilter | this one token is dead |
| `jwt:revoked-before:<email>` | string (epoch seconds) | authentication-services | AuthenticationFilter | all tokens of this user issued before this time are dead |

---

## 9. Settings

From config-server: `config-server/src/main/resources/configurations/gateway-services.yml`
(JWT settings come from the shared `application.yml` there).

| Setting | Default | Meaning |
|---|---|---|
| `server.port` | 8080 | gateway port |
| `applications.rateLimit.requestsPerMinute` | 100 | normal limit per IP |
| `applications.rateLimit.authRequestsPerMinute` | 10 | limit on login-type endpoints |
| `applications.rateLimit.trustedProxyCount` | 0 | your own load balancers in front of the gateway. 0 = use connection IP. 1 = use the IP your load balancer wrote in `X-Forwarded-For` |
| `applications.jwtConfig.prefix` | `Bearer` | word before the token in `Authorization` |
| `applications.jwtConfig.publicKey` | — | auth service's RSA public key (base64) |
| `applications.cors.allowedOrigins` | `http://localhost:[*]` | websites allowed to call the API from a browser (CORS), comma-separated. `[*]` = any port. Add your frontend, e.g. `http://localhost:[*],https://app.example.com` |

---

## 10. Where the code is

```
src/main/java/com/mycompany/gatewayservices/
├── GatewayServicesApplication.java    start-up; creates the default API keys in Redis
├── route/
│   ├── GatewayRouteConfiguration.java URL -> service mapping (section 3)
│   └── RouterValidator.java           list of public endpoints (no JWT needed)
├── filter/
│   ├── RateLimitFilter.java           check 1: rate limit
│   ├── ApiKeyFilter.java              check 2: API key
│   └── AuthenticationFilter.java      check 3: JWT
├── configuration/
│   ├── CorsConfig.java                which websites may call the API from a browser
│   ├── JwtTokenService.java           verifies token signature / expiry / type
│   ├── TokenRevocationService.java    asks Redis "was this token revoked?"
│   ├── RedisHashComponent.java        small helper for the "apiKeys" hash
│   └── RedisConfig.java               Redis connection
├── constant/AppConstant.java          route ids, header name "gatewayKey", Redis key "apiKeys"
├── domain/ApiKey.java                 { key, services[] }
└── errorAttribute/GatewayErrorAttributes.java   JSON error format (section 6)
```

Tests: [GatewayServicesApplicationTests.java](src/test/java/com/mycompany/gatewayservices/GatewayServicesApplicationTests.java)
cover every rule in this document (rate limit, API key, JWT, revocation, CORS, load balancing).
Run with Java 17+: `mvn test`.

---

## 11. Known limits

- **Revocation is only checked by the gateway.** A service called directly (not through the gateway)
  still accepts a logged-out token until it expires. Keep services unreachable from outside.
- **The API key is written to the logs** by `ApiKeyFilter` (`log.info("Api key: ...")`).
- **`ApiKeyFilter` reads Redis on the request thread** (blocking). If Redis is slow, the gateway slows down;
  if Redis is down, API-key checks answer 500.
- **The default API keys are in the source code.** Fine for development; in production create keys
  in Redis yourself and remove the defaults.
