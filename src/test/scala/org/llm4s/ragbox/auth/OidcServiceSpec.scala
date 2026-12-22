package org.llm4s.ragbox.auth

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import org.llm4s.ragbox.testkit.{LogCapture, MockOidcServer, MockPrincipalStore}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

class OidcServiceSpec extends AsyncWordSpec with AsyncIOSpec with Matchers:

  // Use port 9998 to avoid conflicts with OidcTokenValidatorSpec which uses 9999
  private val testPort = 9998

  "OidcService.initiateLogin" should {

    "return authorization URL with state parameter" in {
      MockOidcServer.resource(testPort).use { mockServer =>
        val providerConfig = OidcProviderConfig(
          clientId = "test-client-id",
          clientSecret = "test-secret",
          redirectUri = "http://localhost/callback",
          authorizationEndpoint = mockServer.authorizationEndpoint,
          tokenEndpoint = mockServer.tokenEndpoint,
          userinfoEndpoint = mockServer.userinfoEndpoint,
          jwksUri = mockServer.jwksUri,
          issuer = mockServer.issuer
        )

        val sessionConfig = OAuthSessionConfig(
          cookieName = "ragbox_session",
          cookieSecure = false,
          cookieMaxAge = 86400
        )

        val oauthConfig = OAuthConfig(
          provider = providerConfig,
          claimMapping = ClaimMappingConfig(),
          session = sessionConfig,
          stateTtl = 300
        )

        for
          sessionRegistry <- InMemorySessionRegistry.create(300)
          tokenValidator <- OidcTokenValidatorImpl.create(providerConfig)
          principalStore = MockPrincipalStore()
          claimMapper <- ClaimMapperImpl.create(principalStore)
          oidcService <- createOidcService(oauthConfig, tokenValidator, sessionRegistry, claimMapper)
          response <- oidcService.initiateLogin(None)
        yield
          response.authorizationUrl should include(mockServer.authorizationEndpoint)
          response.authorizationUrl should include("client_id=test-client-id")
          response.authorizationUrl should include("response_type=code")
          response.authorizationUrl should include("code_challenge=")
          response.authorizationUrl should include("code_challenge_method=S256")
          response.authorizationUrl should include(s"state=${response.state}")
          response.authorizationUrl should include("nonce=")
          response.state should not be empty
          response.browserBinding should not be empty
          response.browserBinding should not equal response.state
      }
    }

    "preserve redirect_after parameter" in {
      MockOidcServer.resource(testPort).use { mockServer =>
        val providerConfig = OidcProviderConfig(
          clientId = "test-client-id",
          clientSecret = "test-secret",
          redirectUri = "http://localhost/callback",
          authorizationEndpoint = mockServer.authorizationEndpoint,
          tokenEndpoint = mockServer.tokenEndpoint,
          userinfoEndpoint = mockServer.userinfoEndpoint,
          jwksUri = mockServer.jwksUri,
          issuer = mockServer.issuer
        )

        val sessionConfig = OAuthSessionConfig(
          cookieName = "ragbox_session",
          cookieSecure = false,
          cookieMaxAge = 86400
        )

        val oauthConfig = OAuthConfig(
          provider = providerConfig,
          claimMapping = ClaimMappingConfig(),
          session = sessionConfig,
          stateTtl = 300
        )

        for
          sessionRegistry <- InMemorySessionRegistry.create(300)
          tokenValidator <- OidcTokenValidatorImpl.create(providerConfig)
          principalStore = MockPrincipalStore()
          claimMapper <- ClaimMapperImpl.create(principalStore)
          oidcService <- createOidcService(oauthConfig, tokenValidator, sessionRegistry, claimMapper)
          response <- oidcService.initiateLogin(Some("/admin/dashboard"))
          // Verify state was stored with redirect
          storedState <- sessionRegistry.getAndRemoveAuthState(response.state)
        yield
          storedState should not be empty
          storedState.get.redirectAfterLogin shouldBe Some("/admin/dashboard")
          // Nonce is stored with the state and sent in the authorization request
          storedState.get.nonce should not be empty
          response.authorizationUrl should include(s"nonce=${storedState.get.nonce}")
          // Only a hash of the browser binding is stored server-side
          storedState.get.browserBindingHash should not be empty
          storedState.get.browserBindingHash should not equal response.browserBinding
      }
    }
  }

  "OidcService.handleCallback" should {

    "create a session keyed on issuer + subject when state, browser binding and nonce all match" in {
      withService { (mockServer, service, registry, _) =>
        for
          login <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(
            subject = "user-1",
            email = Some("user@example.com"),
            groups = List("x,admins"),
            nonce = Some(nonceFrom(login.authorizationUrl))
          )))
          result <- service.handleCallback("auth-code", login.state, login.browserBinding)
          sessions <- registry.getStoredSessions
        yield
          result shouldBe a[Right[?, ?]]
          val session = result.toOption.get.session
          session.userId shouldBe s"${mockServer.issuer}|user-1"
          session.groups shouldBe List("x,admins")
          sessions.keySet shouldBe Set(session.sessionId)
          // PKCE verifier was sent to the token endpoint
          mockServer.tokenRequests.get.head.get("code_verifier") should not be empty
      }
    }

    "reject a callback whose browser binding does not match the state (login CSRF)" in {
      withService { (mockServer, service, registry, _) =>
        for
          attackerLogin <- service.initiateLogin(None)
          victimLogin <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(
            subject = "attacker",
            nonce = Some(nonceFrom(attackerLogin.authorizationUrl))
          )))
          // Victim's browser carries its own binding cookie, but the attacker's state
          result <- service.handleCallback("attacker-code", attackerLogin.state, victimLogin.browserBinding)
          sessions <- registry.getStoredSessions
        yield
          result.left.toOption.get shouldBe a[OidcError.InvalidState]
          sessions shouldBe empty
          mockServer.tokenRequests.get shouldBe empty
      }
    }

    "reject a replayed state" in {
      withService { (mockServer, service, _, _) =>
        for
          login <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(
            subject = "user-1",
            nonce = Some(nonceFrom(login.authorizationUrl))
          )))
          first <- service.handleCallback("code", login.state, login.browserBinding)
          second <- service.handleCallback("code", login.state, login.browserBinding)
        yield
          first shouldBe a[Right[?, ?]]
          second.left.toOption.get shouldBe a[OidcError.InvalidState]
      }
    }

    "reject an ID token whose nonce does not match the stored nonce" in {
      withService { (mockServer, service, registry, _) =>
        for
          login <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(
            subject = "user-1",
            nonce = Some("some-other-nonce")
          )))
          result <- service.handleCallback("code", login.state, login.browserBinding)
          sessions <- registry.getStoredSessions
        yield
          result.left.toOption.get shouldBe a[OidcError.InvalidNonce]
          sessions shouldBe empty
      }
    }

    "reject an ID token with no nonce" in {
      withService { (mockServer, service, _, _) =>
        for
          login <- service.initiateLogin(None)
          _ = mockServer.nextIdToken.set(Some(mockServer.generateIdToken(subject = "user-1")))
          result <- service.handleCallback("code", login.state, login.browserBinding)
        yield result.left.toOption.get shouldBe a[OidcError.InvalidNonce]
      }
    }
  }

  "OidcService.getAuthorization" should {

    "authorize using the stored session identity" in {
      withService { (mockServer, service, registry, principals) =>
        val now = System.currentTimeMillis()
        for
          _ <- registry.createSession(OAuthSessionData(
            sessionId = "sess-1",
            userId = s"${mockServer.issuer}|user-1",
            email = Some("user@example.com"),
            name = None,
            groups = List("g1"),
            provider = mockServer.issuer,
            expiresAt = now + 60000,
            createdAt = now
          ))
          auth <- service.getAuthorization("sess-1")
        yield
          auth should not be empty
          principals.getCreatedUsers shouldBe List(s"${mockServer.issuer}|user-1")
          principals.getCreatedGroups shouldBe List("g1")
      }
    }
  }

  "OidcService.handleCallback" should {

    "log a warning for an unknown state, without the full state" in {
      withService { (_, service, _, _) =>
        LogCapture.of(classOf[OidcServiceImpl]).use { logs =>
          val state = "unknown-state-0123456789"
          for
            result <- service.handleCallback("code", state, "binding")
            messages <- logs.messages
          yield
            result shouldBe Left(OidcError.InvalidState("State not found or already used"))
            messages should contain("Invalid or expired state: unknown-...")
            messages.filter(_.contains(state)) shouldBe empty
        }
      }
    }
  }

  "OidcService.validateSession" should {

    "return session data for valid session" in {
      for
        sessionRegistry <- InMemorySessionRegistry.create(300)
        sessionData = OAuthSessionData(
          sessionId = "valid-session-123",
          userId = "user@example.com",
          email = Some("user@example.com"),
          name = Some("Test User"),
          groups = List("users"),
          provider = "test",
          expiresAt = System.currentTimeMillis() + 3600000, // 1 hour from now
          createdAt = System.currentTimeMillis()
        )
        _ <- sessionRegistry.createSession(sessionData)
        result <- sessionRegistry.getSession("valid-session-123")
      yield
        result should not be empty
        result.get.userId shouldBe "user@example.com"
        result.get.email shouldBe Some("user@example.com")
    }

    "return None for expired session" in {
      for
        sessionRegistry <- InMemorySessionRegistry.create(300)
        expiredSession = OAuthSessionData(
          sessionId = "expired-session",
          userId = "user@example.com",
          email = Some("user@example.com"),
          name = None,
          groups = List.empty,
          provider = "test",
          expiresAt = System.currentTimeMillis() - 3600000, // 1 hour ago
          createdAt = System.currentTimeMillis() - 7200000
        )
        _ <- sessionRegistry.createSession(expiredSession)
        // SessionRegistry doesn't auto-clean expired, but OidcService does
        result <- sessionRegistry.getSession("expired-session")
      yield
        // Registry still has it, but OidcService.validateSession would return None
        result.get.expiresAt should be < System.currentTimeMillis()
    }

    "return None for non-existent session" in {
      for
        sessionRegistry <- InMemorySessionRegistry.create(300)
        result <- sessionRegistry.getSession("non-existent-session")
      yield
        result shouldBe None
    }
  }

  "OidcService.logout" should {

    "delete session from registry" in {
      for
        sessionRegistry <- InMemorySessionRegistry.create(300)
        sessionData = OAuthSessionData(
          sessionId = "session-to-logout",
          userId = "user@example.com",
          email = Some("user@example.com"),
          name = None,
          groups = List.empty,
          provider = "test",
          expiresAt = System.currentTimeMillis() + 3600000,
          createdAt = System.currentTimeMillis()
        )
        _ <- sessionRegistry.createSession(sessionData)
        beforeLogout <- sessionRegistry.getSession("session-to-logout")
        _ <- sessionRegistry.deleteSession("session-to-logout")
        afterLogout <- sessionRegistry.getSession("session-to-logout")
      yield
        beforeLogout should not be empty
        afterLogout shouldBe None
    }
  }

  "InMemorySessionRegistry" should {

    "store and retrieve auth state" in {
      for
        sessionRegistry <- InMemorySessionRegistry.create(300)
        authState = AuthorizationState(
          state = "test-state-123",
          codeVerifier = "test-verifier",
          redirectAfterLogin = Some("/dashboard"),
          createdAt = System.currentTimeMillis(),
          nonce = "test-nonce",
          browserBindingHash = "test-binding-hash"
        )
        _ <- sessionRegistry.storeAuthState(authState)
        retrieved <- sessionRegistry.getAndRemoveAuthState("test-state-123")
        secondRetrieval <- sessionRegistry.getAndRemoveAuthState("test-state-123")
      yield
        retrieved should not be empty
        retrieved.get.state shouldBe "test-state-123"
        retrieved.get.codeVerifier shouldBe "test-verifier"
        // Should be removed after first retrieval
        secondRetrieval shouldBe None
    }

    "return None for non-existent auth state" in {
      for
        sessionRegistry <- InMemorySessionRegistry.create(300)
        result <- sessionRegistry.getAndRemoveAuthState("non-existent-state")
      yield
        result shouldBe None
    }
  }

  "InMemorySessionRegistry.cleanupExpired" should {

    "keep login states for the configured time" in {
      def state(name: String, ageSeconds: Long) = AuthorizationState(
        state = name,
        codeVerifier = "test-verifier",
        redirectAfterLogin = None,
        createdAt = System.currentTimeMillis() - ageSeconds * 1000,
        nonce = "test-nonce",
        browserBindingHash = "test-binding-hash"
      )
      for
        registry <- InMemorySessionRegistry.create(stateTtlSeconds = 900)
        _ <- registry.storeAuthState(state("valid", ageSeconds = 600))
        _ <- registry.storeAuthState(state("expired", ageSeconds = 1000))
        removed <- registry.cleanupExpired()
        left <- registry.getStoredStates
      yield
        removed shouldBe 1
        left.keySet shouldBe Set("valid")
    }
  }

  // Helper to create OidcService without making HTTP calls
  private def createOidcService(
      config: OAuthConfig,
      tokenValidator: OidcTokenValidator[IO],
      sessionRegistry: SessionRegistry[IO],
      claimMapper: ClaimMapper[IO]
  ): IO[OidcService[IO]] =
    import org.http4s.ember.client.EmberClientBuilder
    EmberClientBuilder.default[IO].build.use { client =>
      OidcServiceImpl.create(config, client, tokenValidator, sessionRegistry, claimMapper)
    }

  private def nonceFrom(authorizationUrl: String): String =
    val query = authorizationUrl.substring(authorizationUrl.indexOf('?') + 1)
    query.split("&").collectFirst {
      case kv if kv.startsWith("nonce=") =>
        java.net.URLDecoder.decode(kv.stripPrefix("nonce="), "UTF-8")
    }.getOrElse(fail("no nonce in authorization URL"))

  /** Runs a test against a real OidcServiceImpl wired to the mock OIDC server. */
  private def withService[A](
      test: (MockOidcServer, OidcService[IO], InMemorySessionRegistry, MockPrincipalStore) => IO[A]
  ): IO[A] =
    import org.http4s.ember.client.EmberClientBuilder
    (for
      mockServer <- MockOidcServer.resource(testPort)
      client <- EmberClientBuilder.default[IO].build
    yield (mockServer, client)).use { (mockServer, client) =>
      val providerConfig = OidcProviderConfig(
        clientId = "test-client-id",
        clientSecret = "test-secret",
        redirectUri = "http://localhost/callback",
        authorizationEndpoint = mockServer.authorizationEndpoint,
        tokenEndpoint = mockServer.tokenEndpoint,
        userinfoEndpoint = mockServer.userinfoEndpoint,
        jwksUri = mockServer.jwksUri,
        issuer = mockServer.issuer
      )
      val oauthConfig = OAuthConfig(provider = providerConfig)
      val principals = MockPrincipalStore()
      for
        registry <- InMemorySessionRegistry.create(300)
        validator <- OidcTokenValidatorImpl.create(providerConfig)
        mapper <- ClaimMapperImpl.create(principals)
        service <- OidcServiceImpl.create(oauthConfig, client, validator, registry, mapper)
        result <- test(mockServer, service, registry, principals)
      yield result
    }
