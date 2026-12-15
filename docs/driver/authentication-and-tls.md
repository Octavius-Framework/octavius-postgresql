# Authentication and TLS

*A Roman signet pressed into wax said who had sealed the tablet, and nothing about who had carried it. A courier who
broke the seal, read the letter and sealed it again with a ring cut to look the same delivered something that looked
untouched. The seal proved something only to a reader who knew the ring. The driver works the same way: it hands no
password and no token to a connection that is not encrypted, it ties the login to the certificate on the wire, and
`verify-full` is the reader who knows the ring.*

How a login authenticates is the server's choice, in `pg_hba.conf`, and the driver answers it or refuses. The properties
for all of it are in the [configuration reference](initialization.md#configuration-reference).

Contents:
* [What the driver answers](#what-the-driver-answers)
* [TLS](#tls)
* [Channel binding](#channel-binding)
* [OAuth](#oauth)

## What the driver answers

| The server asks for                                              | Result                                                                                     |
|:-----------------------------------------------------------------|:-------------------------------------------------------------------------------------------|
| SCRAM-SHA-256-PLUS                                               | Connected, bound to the TLS channel.                                                       |
| SCRAM-SHA-256-PLUS, its certificate signed with Ed25519 or Ed448 | `InitializationException(UNSUPPORTED_MECHANISM)`; see [Channel binding](#channel-binding). |
| SCRAM-SHA-256                                                    | Connected.                                                                                 |
| SCRAM over more iterations than `scramMaxIterations`             | `InitializationException(WITHHELD_CREDENTIALS)`; nothing is computed or sent.              |
| Nothing (`trust`, `cert`)                                        | Connected.                                                                                 |
| A cleartext password, over TLS                                   | Connected; the password goes out as it is, inside TLS.                                     |
| A cleartext password, in plaintext                               | `InitializationException(WITHHELD_CREDENTIALS)`                                            |
| An OAuth bearer token, over TLS                                  | Connected, with the token a provider gives; see [OAuth](#oauth).                           |
| An OAuth bearer token, in plaintext                              | `InitializationException(WITHHELD_CREDENTIALS)`; no token is asked for.                    |
| MD5                                                              | `InitializationException(WITHHELD_CREDENTIALS)`                                            |
| GSSAPI, SSPI, anything else                                      | `InitializationException(UNSUPPORTED_MECHANISM)`                                           |
| A second request for credentials in one login                    | `InitializationException(PROTOCOL_VIOLATION)`; nothing is computed or sent.                |

The server asks for a cleartext password under the `password`, `ldap`, `pam` and `radius` lines of `pg_hba.conf`, and
the password then travels as typed. So the driver sends it only on an encrypted connection, and `sslmode=require` or
above makes sure the connection is one. `channelBinding=require` refuses the exchange before the password leaves the
JVM, because no cleartext login can be bound to the channel.

MD5 is asked for only for a role whose password is still stored as an MD5 hash. `ALTER ROLE … PASSWORD …` stores it
again as SCRAM, PostgreSQL 18's default, and the server then asks for SCRAM.

How many iterations a SCRAM login costs is the server's to name, and the driver computes them on the connecting thread,
where `loginTimeout` does not stop it. So it computes no more than `scramMaxIterations`, 100 000 unless set, and only
once per login: PostgreSQL asks for credentials once, and a server asking again is refused before anything is computed.
PostgreSQL stores a password with 4096 iterations, or with what `scram_iterations` said when the password was set; a
role stored with more than the limit needs `scramMaxIterations` raised to match.

## TLS

| `SslMode`     | Behaviour                                                                                                                |
|:--------------|:-------------------------------------------------------------------------------------------------------------------------|
| `DISABLE`     | No TLS request is sent at all.                                                                                           |
| `PREFER`      | Ask for TLS; fall back to a plaintext connection if the server declines. Default.                                        |
| `REQUIRE`     | Encrypt or fail, but without certificate verification.                                                                   |
| `VERIFY_CA`   | Require TLS and verify the server certificate against `sslrootcert` when given, otherwise the JVM's default trust store. |
| `VERIFY_FULL` | Also verify that the certificate matches the hostname.                                                                   |

The handshake is restricted to TLS 1.2 and 1.3. A server that refuses TLS under `REQUIRE`, `VERIFY_CA` or `VERIFY_FULL`,
or a certificate the two verifying modes refuse, produces an `InitializationException(SSL_ERROR)` naming the mode. The
default, `PREFER`, accepts plaintext from a server without TLS; set `REQUIRE` or stronger where that is not acceptable.

A [cancel request](queries.md#cancelling-a-query-in-flight) opens a second connection, and it negotiates under the same
settings. The properties are in the [configuration reference](initialization.md#ssl).

### Direct TLS

Under the default, `POSTGRES`, the driver asks for TLS with an `SSLRequest` and starts the handshake once the server
agrees. `DIRECT` starts the handshake as soon as the socket connects, as libpq's `sslnegotiation=direct` does. That is a
round trip less for every connection opened, a cancel request's included, and the stream is TLS from its first byte, so
a proxy that routes TLS by server name can pass it on without knowing PostgreSQL's protocol. A host name with a dot in
it goes out as that name (SNI); `localhost` does not.

* It needs `sslMode` of `REQUIRE` or stronger. Under `PREFER` or `DISABLE` the connection fails with
  `InvalidOperationException(INVALID_ARGUMENT)` before anything connects, since a server that turned direct TLS away
  could only be retried in plaintext.
* The handshake offers ALPN `postgresql`, which PostgreSQL requires for it, and fails with `SSL_ERROR` if the other end
  completes it without agreeing to `postgresql`: that is something in between terminating TLS. After an `SSLRequest`
  the handshake offers no ALPN.
* A pooler or proxy that expects an `SSLRequest` first drops a direct handshake, and the connection fails with
  `SSL_ERROR`. Such a setup stays on `POSTGRES`.

## Channel binding

Under `sslmode=require` the connection is encrypted, but the driver accepts whatever certificate the server presents.
Channel binding closes that gap: the SCRAM proof is computed over a hash of the certificate on the wire, so an
intermediary that terminated TLS with a certificate of its own cannot relay the exchange. How hard the driver insists is
the `channelBinding` property:

| Value     | Behaviour                                                                |
|:----------|:-------------------------------------------------------------------------|
| `prefer`  | Bind when the connection is encrypted and the server offers it. Default. |
| `require` | Refuse to log in at all unless the exchange was bound.                   |
| `disable` | Never offer it; the exchange declares no support for binding.            |

PostgreSQL offers `SCRAM-SHA-256-PLUS` on every encrypted connection, so under the default every TLS login to it is
bound. What `require` adds is the failure: without TLS, against a server that does not offer binding, or where the
server let the login through without asking, as `trust` does, it throws `InitializationException(UNSUPPORTED_MECHANISM)`
rather than logging in unbound.

A certificate signed with Ed25519 or Ed448 cannot be bound: the hash is taken with the digest the certificate was signed
with, and those signatures use none. The driver refuses such a login under `prefer` as under `require`, before the
exchange begins, with `UNSUPPORTED_MECHANISM` naming the signature, since unbound it could be relayed.
`channelBinding=disable` logs in, unbound.

Binding proves the exchange reached the holder of *that* certificate; whether it is the certificate you meant to reach
is for [`verify-full`](#tls) to check.

> [!NOTE]
> A `SCRAM channel binding negotiation error` from the server means something between you and it rewrote the mechanism
> list: on an encrypted connection where binding was not offered the driver says so in the handshake, and PostgreSQL,
> which always offers it over TLS, reads that as a contradiction.

## OAuth

Under an `oauth` line of `pg_hba.conf`, PostgreSQL 18 asks for a bearer token and checks it with the validator module
the server is configured with. The driver fetches no token itself and makes no HTTP call. Your application has a token
from its identity provider, and hands it over through an `OAuthTokenProvider`:

```kotlin
import io.github.octaviusframework.driver.auth.OAuthTokenProvider
import io.github.octaviusframework.driver.auth.OAuthTokenRequest

object CuriaTokenProvider : OAuthTokenProvider {
    override fun token(request: OAuthTokenRequest): String =
        identityProvider.accessToken(scope = "openid curia")
}
```

```kotlin
properties.oauthTokenProviderClassName = "com.example.CuriaTokenProvider"
// or on the URL: ?oauthTokenProviderClassName=com.example.CuriaTokenProvider
```

A provider that needs something passed to its constructor is built in code and set as `oauthTokenProvider`. Both ways go
as they do [for a notice handler](initialization.md#handling-them-yourself), down to a Kotlin `object` being shared by
every connection. A class name that does not lead to an `OAuthTokenProvider` fails every login with
`TOKEN_PROVIDER_FAILED`, those that ask for no token too.

The provider is asked at every login that asks for a token, so a pool opening ten connections asks ten times, and
keeping a token until it expires is the provider's to do. `request` says which server, user and database it is for. It
runs on the thread opening the connection, while the server waits, and its time counts toward `loginTimeout`: a provider
still running when that passes is not stopped, and the login fails as timed out once the provider returns. The server
also ends a login that takes longer than its `authentication_timeout`. A flow that waits on a person, such as a device
code, belongs before the connection is opened.

The driver never asks the server which issuer and scope it expects: the provider is configured with them, as the
`oauth` line is. It returns the token alone, without `Bearer ` in front.

The token is the credential itself, so the driver sends it only on an encrypted connection; on any other it refuses
with `WITHHELD_CREDENTIALS`, as it does a cleartext password, before the provider is asked. `sslmode=require` encrypts
without checking who is at the other end, and `verify-full` makes sure the token goes to the server you named. A token
cannot be bound to the channel, so `channelBinding=require` refuses an OAuth login too, with `UNSUPPORTED_MECHANISM`.

| What happens                                    | Result                                                                     |
|:------------------------------------------------|:---------------------------------------------------------------------------|
| No provider is configured                       | `InitializationException(WITHHELD_CREDENTIALS)`                            |
| The provider throws                             | `InitializationException(TOKEN_PROVIDER_FAILED)`, what it threw as `cause` |
| It returns something that is not a bearer token | `InitializationException(TOKEN_PROVIDER_FAILED)`; nothing is sent          |
| The server refuses the token                    | `InitializationException(SERVER_REJECTED_CREDENTIALS)`, `sqlState` `28000` |

No token appears in the exception or in the driver's log, refused or not, and neither does one the driver would not
send.
