package me.lvca.alba.protocol.auth

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import me.lvca.alba.protocol.account.AppleSessionSnapshot
import me.lvca.alba.protocol.account.AppleSessionStore
import me.lvca.alba.protocol.account.AppleSignInResult
import me.lvca.alba.protocol.account.ICloudAccountManager
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.PersistedCookie
import me.lvca.alba.protocol.account.TwoFactorDelivery
import me.lvca.alba.protocol.network.AppleHttpRequest
import me.lvca.alba.protocol.network.AppleHttpResponse
import me.lvca.alba.protocol.network.AppleHttpTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream

class AppleAuthenticationServiceTest {
    @Test fun authenticationRunsOnItsDispatcherAndReturnsToCaller() = runBlocking {
        val caller = Thread.currentThread()
        java.util.concurrent.Executors.newSingleThreadExecutor { task -> Thread(task, "auth-computation-test") }
            .asCoroutineDispatcher().use { dispatcher ->
                val delegate = ScriptedTransport()
                val threads = mutableListOf<String>()
                val transport = object : AppleHttpTransport by delegate {
                    override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse {
                        threads += Thread.currentThread().name
                        return delegate.execute(request)
                    }
                }
                val service = AppleAuthenticationService(transport,
                    clientIdProvider = {
                        assertTrue(Thread.currentThread().name.startsWith("auth-computation-test"))
                        CLIENT_ID
                    }, computationDispatcher = dispatcher)
                service.signIn(APPLE_ID, PASSWORD)
                service.resendTwoFactor()
                service.submitTwoFactor("123456")
                assertTrue(threads.isNotEmpty())
                assertTrue(threads.all { it.startsWith("auth-computation-test") })
                assertEquals(caller, Thread.currentThread())
            }
    }

    @Test fun `restoration preserves verified profile name and account services`() = runBlocking {
        val transport = ScriptedTransport(validateBody = """{
            "dsInfo":{"dsid":"123456789","hsaVersion":2,"fullName":"Alex Example"},
            "hsaTrustedBrowser":true,
            "webservices":{"ckdatabasews":{"url":"https://p02-ckdatabasews.icloud.com"},
                "account":{"url":"https://p02-setup.icloud.com"},
                "contacts":{"url":"https://p02-contactsws.icloud.com"}}
        }""")
        val restored = requireNotNull(AppleAuthenticationService(transport).restore(savedSession()))
        assertEquals("Alex Example", restored.displayName)
        assertEquals("https://p02-contactsws.icloud.com", restored.webservices["contacts"])
        assertEquals("https://p02-setup.icloud.com", restored.webservices["account"])
    }

    @Test fun `the shared streams service is kept so legacy and subscribed shared albums load`() = runBlocking {
        // As validate lists it: without it, shared albums others shared through shared streams silently disappeared.
        val transport = ScriptedTransport(validateBody = """{
            "dsInfo":{"dsid":"123456789","hsaVersion":2},
            "hsaTrustedBrowser":true,
            "webservices":{"ckdatabasews":{"url":"https://p02-ckdatabasews.icloud.com:443","pcsRequired":true,"status":"active"},
                "sharedstreams":{"url":"https://p130-sharedstreams.icloud.com:443","status":"active"}}
        }""")
        val restored = requireNotNull(AppleAuthenticationService(transport).restore(savedSession()))
        assertEquals("https://p130-sharedstreams.icloud.com:443", restored.webservices["sharedstreams"])
    }

    @Test
    fun `expired validation renews with saved token and trust without password flow`() = runBlocking {
        val saved = savedSession()
        val transport = ScriptedTransport(validateCode = 401)
        val service = AppleAuthenticationService(transport, clientIdProvider = { "replacement-client" })

        val restored = requireNotNull(service.restore(saved))

        assertEquals(saved.clientId, restored.clientId)
        assertEquals(saved.accountName, restored.accountName)
        assertEquals(
            listOf("POST /setup/ws/1/validate", "POST /setup/ws/1/accountLogin"),
            transport.requests.map { "${it.method} ${pathWithoutQuery(it.url)}" },
        )
        val login = transport.requests.last()
        assertTrue(login.url.contains("clientId=${saved.clientId}"))
        assertTrue(login.body.orEmpty().contains("\"dsWebAuthToken\":\"${saved.sessionToken}\""))
        assertTrue(login.body.orEmpty().contains("\"trustToken\":\"${saved.trustToken}\""))
        assertTrue(login.body.orEmpty().contains("\"extended_login\":true"))
        assertEquals(0, transport.clearCount)
    }

    @Test
    fun `same account password renewal keeps trusted identity while account switch clears it`() = runBlocking {
        val saved = savedSession()
        val trustToken = requireNotNull(saved.trustToken)
        val sameAccount = ScriptedTransport()
        val sameService = AppleAuthenticationService(sameAccount, clientIdProvider = { "replacement-client" })

        sameService.signIn(saved.accountName.uppercase(), PASSWORD, saved)

        assertEquals(0, sameAccount.clearCount)
        assertEquals(saved, sameAccount.restoredSession)
        assertTrue(sameAccount.requests.first().url.contains("state=${saved.clientId}"))
        assertTrue(sameAccount.requests.first { pathWithoutQuery(it.url) == "/appleauth/auth/signin/complete" }
            .body.orEmpty().contains(trustToken))

        val switchedAccount = ScriptedTransport()
        val switchedService = AppleAuthenticationService(switchedAccount, clientIdProvider = { "replacement-client" })
        switchedService.signIn("other@example.com", PASSWORD, saved)

        assertEquals(1, switchedAccount.clearCount)
        assertEquals(null, switchedAccount.restoredSession)
        assertTrue(switchedAccount.requests.first().url.contains("state=replacement-client"))
        assertFalse(switchedAccount.requests.first { pathWithoutQuery(it.url) == "/appleauth/auth/signin/complete" }
            .body.orEmpty().contains(trustToken))
    }

    @Test
    fun `restored service inventory replaces stale upload partition or removes it`() = runBlocking {
        for (uploadService in listOf("", """, "photosupload":{"url":"https://p42-photosupload.icloud.com"}""")) {
            val transport = ScriptedTransport(validateBody = """{
                "dsInfo":{"dsid":"123456789","hsaVersion":2},
                "hsaTrustedBrowser":true,
                "webservices":{"ckdatabasews":{"url":"https://p02-ckdatabasews.icloud.com"}$uploadService}
            }""")
            val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })
            service.signIn(APPLE_ID, PASSWORD)
            val saved = service.submitTwoFactor("123456")
            val restored = requireNotNull(service.restore(saved))
            assertEquals("https://p02-ckdatabasews.icloud.com", restored.webservices["ckdatabasews"])
            assertEquals(if (uploadService.isEmpty()) null else "https://p42-photosupload.icloud.com",
                restored.webservices["photosupload"])
        }
    }

    @Test
    fun `web only account remains a valid session without a Photos service`() = runBlocking {
        val transport = ScriptedTransport(validateBody = """{
            "dsInfo":{"dsid":"123456789","hsaVersion":2},
            "hsaTrustedBrowser":true,
            "webservices":{}
        }""")
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })

        val restored = requireNotNull(service.restore(savedSession()))

        assertTrue(restored.webservices.isEmpty())
        assertEquals("123456789", restored.dsid)
    }

    @Test
    fun `trusted device flow establishes resumable session without sending password`() = runBlocking {
        val transport = ScriptedTransport()
        val service = AppleAuthenticationService(
            transport = transport,
            clientIdProvider = { CLIENT_ID },
        )

        val signIn = service.signIn(APPLE_ID, PASSWORD)

        assertEquals(
            AppleSignInResult.RequiresTwoFactor(
                appleId = APPLE_ID,
                delivery = TwoFactorDelivery.TRUSTED_DEVICE,
            ),
            signIn,
        )

        service.resendTwoFactor()
        val snapshot = service.submitTwoFactor("123456")

        assertEquals(APPLE_ID, snapshot.accountName)
        assertEquals(CLIENT_ID, snapshot.clientId)
        assertEquals("123456789", snapshot.dsid)
        assertEquals("https://p01-ckdatabasews.icloud.com", snapshot.webservices["ckdatabasews"])
        assertEquals("https://p99-photosupload.icloud.com", snapshot.webservices["photosupload"])
        assertEquals("session-token", snapshot.sessionToken)
        assertEquals("trust-token", snapshot.trustToken)
        assertEquals(listOf("session-cookie"), snapshot.cookies.map(PersistedCookie::name))
        assertEquals(
            listOf(
                "GET /appleauth/auth/authorize/signin",
                "POST /appleauth/auth/signin/init",
                "POST /appleauth/auth/signin/complete",
                "GET /appleauth/auth",
                // The page offered no trusted number, so the same endpoint is asked for JSON.
                "GET /appleauth/auth",
                "GET /appleauth/auth/verify/trusteddevice",
                "GET /appleauth/auth/verify/trusteddevice",
                "POST /appleauth/auth/verify/trusteddevice/securitycode",
                "GET /appleauth/auth/2sv/trust",
                "POST /setup/ws/1/accountLogin",
            ),
            transport.requests.map { "${it.method} ${pathWithoutQuery(it.url)}" },
        )
        val serializedRequests = transport.requests.joinToString("\n") { request ->
            request.headers.toString() + request.body.orEmpty()
        }
        assertFalse(serializedRequests.contains(PASSWORD))
        assertTrue(transport.requests[1].body.orEmpty().contains("\"a\""))
        assertTrue(transport.requests[1].headers.containsKey("X-Apple-FD-Client-Info"))
        assertTrue(transport.requests[2].body.orEmpty().contains("\"m1\""))
        assertTrue(transport.requests[7].body.orEmpty().contains("123456"))
        assertEquals("scnt-value", transport.requests[7].headers["scnt"])
        assertEquals("session-id", transport.requests[7].headers["X-Apple-ID-Session-Id"])
    }

    /** Every request sign-in sends, exactly: method, URL, headers in order, and body. Only the SRP values vary per run. */
    @Test
    fun `sign in sends exactly these requests on both code routes`() = runBlocking {
        val trustedDevice = ScriptedTransport()
        AppleAuthenticationService(trustedDevice, clientIdProvider = { CLIENT_ID }).run {
            signIn(APPLE_ID, PASSWORD)
            resendTwoFactor()
            submitTwoFactor("123456")
        }
        val sms = ScriptedTransport(
            trustedDeviceCode = 404,
            authJson = """{"trustedPhoneNumbers":[{"id":7,"numberWithDialCode":"+39 ••• ••• ••34"}]}""",
        )
        AppleAuthenticationService(sms, clientIdProvider = { CLIENT_ID }).run {
            signIn(APPLE_ID, PASSWORD)
            resendTwoFactor()
            submitTwoFactor("654321")
        }
        // AUTH and SESSION stand for the headers every Apple ID request carries, before and after signin/complete.
        fun wire(transport: ScriptedTransport) = transport.requests.joinToString("\n") { request ->
            val headers = request.headers.toString().replace(AUTH_HEADERS, "AUTH").replace(SESSION_HEADERS, "SESSION")
            val body = request.body?.replace(Regex("\"(a|m1|m2)\":\"[^\"]*\""), "\"$1\":\"…\"")
            "${request.method} ${request.url}\n  $headers\n  $body"
        }
        assertEquals(TRUSTED_DEVICE_WIRE, wire(trustedDevice))
        assertEquals(SMS_WIRE, wire(sms))
    }

    @Test
    fun `modern trusted device route uses bridge and can reopen its prompt`() = runBlocking {
        val transport = ScriptedTransport(bootHtml = BRIDGE_BOOT_HTML, authTypeKey = "authenticationType")
        val bridge = FakeBridge()
        val service = AppleAuthenticationService(
            transport = transport,
            clientIdProvider = { CLIENT_ID },
            trustedDeviceBridge = { bridge },
        )

        val signIn = service.signIn(APPLE_ID, PASSWORD)
        assertEquals(
            AppleSignInResult.RequiresTwoFactor(
                appleId = APPLE_ID,
                delivery = TwoFactorDelivery.TRUSTED_DEVICE,
            ),
            signIn,
        )
        service.resendTwoFactor()
        val snapshot = service.submitTwoFactor("050044")

        assertEquals(2, bridge.startCount)
        assertEquals("050044", bridge.validatedCode)
        assertEquals(2, bridge.closeCount)
        assertEquals("123456789", snapshot.dsid)
        assertEquals(
            listOf(
                "GET /appleauth/auth/authorize/signin",
                "POST /appleauth/auth/signin/init",
                "POST /appleauth/auth/signin/complete",
                "GET /appleauth/auth",
                "GET /appleauth/auth",
                "GET /appleauth/auth/2sv/trust",
                "POST /setup/ws/1/accountLogin",
            ),
            transport.requests.map { "${it.method} ${pathWithoutQuery(it.url)}" },
        )
    }

    @Test
    fun `security keys explain a sign in that offers no code route`() = runBlocking {
        val transport = ScriptedTransport(completeBody = SECURITY_KEY_BODY, trustedDeviceCode = 404)
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })

        val error = runCatching { service.signIn(APPLE_ID, PASSWORD) }.exceptionOrNull() as AppleProtocolException

        assertEquals(AppleProtocolError.SECURITY_KEY_REQUIRED, error.error)
    }

    @Test
    fun `listed security keys do not block a trusted device code Apple still offers`() = runBlocking {
        val service = AppleAuthenticationService(ScriptedTransport(completeBody = SECURITY_KEY_BODY), clientIdProvider = { CLIENT_ID })

        val signIn = service.signIn(APPLE_ID, PASSWORD)

        assertEquals(AppleSignInResult.RequiresTwoFactor(APPLE_ID, TwoFactorDelivery.TRUSTED_DEVICE), signIn)
    }

    @Test
    fun `abandoning the code returns the account to where sign in started`() = runBlocking {
        var saves = 0
        val store = object : AppleSessionStore {
            override suspend fun load(): AppleSessionSnapshot? = null
            override suspend fun save(snapshot: AppleSessionSnapshot) { saves++ }
            override suspend fun clear() = Unit
        }
        val manager = ICloudAccountManager(
            AppleAuthenticationService(ScriptedTransport(completeBody = SECURITY_KEY_BODY), clientIdProvider = { CLIENT_ID }),
            store,
        )
        manager.restore()

        manager.signIn(APPLE_ID, PASSWORD)
        assertTrue(manager.state.value is ICloudAccountState.AwaitingTwoFactor)
        manager.cancelTwoFactor()

        assertEquals(ICloudAccountState.SignedOut, manager.state.value)
        assertEquals(0, saves)
        // Nothing is pending any more, so a second cancel changes nothing.
        manager.cancelTwoFactor()
        assertEquals(ICloudAccountState.SignedOut, manager.state.value)
    }

    @Test
    fun `an empty key list or bare challenge is not a security key account`() = runBlocking {
        val transport = ScriptedTransport(
            completeBody = "{\"authType\":\"hsa2\",\"fsaChallenge\":{},\"keyNames\":[]}",
            trustedDeviceCode = 404,
        )
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })

        val error = runCatching { service.signIn(APPLE_ID, PASSWORD) }.exceptionOrNull() as AppleProtocolException

        assertEquals(AppleProtocolError.UNSUPPORTED_TWO_FACTOR, error.error)
    }

    @Test
    fun `a 409 bootstrap page still opens the trusted device bridge and offers its number`() = runBlocking {
        val bridge = FakeBridge()
        val transport = ScriptedTransport(
            bootHtml = BRIDGE_BOOT_HTML.replace("\"sourceAppId\": 1159,", "\"sourceAppId\": 1159, $PHONE_VERIFICATION,"),
            bootCode = 409,
            bootHeaders = mapOf("content-type" to "text/html; charset=UTF-8"),
        )
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID }, trustedDeviceBridge = { bridge })

        val signIn = service.signIn(APPLE_ID, PASSWORD) as AppleSignInResult.RequiresTwoFactor

        assertEquals(TwoFactorDelivery.TRUSTED_DEVICE, signIn.delivery)
        assertTrue(signIn.smsAvailable)
        assertEquals(1, bridge.startCount)
        assertFalse(transport.requests.any { pathWithoutQuery(it.url) == "/appleauth/auth/verify/trusteddevice" })
    }

    @Test
    fun `a 409 page that is not html is not read as the bootstrap`() = runBlocking {
        val bridge = FakeBridge()
        val transport = ScriptedTransport(
            bootHtml = BRIDGE_BOOT_HTML,
            bootCode = 409,
            bootHeaders = mapOf("content-type" to "application/json"),
        )
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID }, trustedDeviceBridge = { bridge })

        val signIn = service.signIn(APPLE_ID, PASSWORD)

        assertEquals(AppleSignInResult.RequiresTwoFactor(APPLE_ID, TwoFactorDelivery.TRUSTED_DEVICE), signIn)
        assertEquals(0, bridge.startCount)
        assertTrue(transport.requests.any { pathWithoutQuery(it.url) == "/appleauth/auth/verify/trusteddevice" })
    }

    @Test
    fun `an account with only trusted numbers gets its number from the json auth options`() = runBlocking {
        val transport = ScriptedTransport(
            trustedDeviceCode = 404,
            authJson = """{"mode":"sms","trustedPhoneNumbers":[{"id":7,"numberWithDialCode":"+39 ••• ••• ••34"}]}""",
        )
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })

        val signIn = service.signIn(APPLE_ID, PASSWORD)

        assertEquals(AppleSignInResult.RequiresTwoFactor(APPLE_ID, TwoFactorDelivery.SMS, "+39 ••• ••• ••34"), signIn)
        val optionRequests = transport.requests.filter { pathWithoutQuery(it.url) == "/appleauth/auth" }
        assertEquals(listOf("text/html", "application/json"), optionRequests.map { it.headers["Accept"] })
        val sms = transport.requests.last()
        assertEquals("PUT /appleauth/auth/verify/phone", "${sms.method} ${pathWithoutQuery(sms.url)}")
        assertTrue(sms.body.orEmpty().contains("\"id\":\"7\""))
        assertEquals("123456789", service.submitTwoFactor("123456").dsid)
    }

    @Test
    fun `a number on the bootstrap page is kept and the json options are not asked for`() = runBlocking {
        val transport = ScriptedTransport(
            bootHtml = PHONE_BOOT_HTML,
            authJson = """{"trustedPhoneNumbers":[{"id":7,"numberWithDialCode":"+39 ••• ••• ••34"}]}""",
        )
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })

        service.signIn(APPLE_ID, PASSWORD)
        val sms = service.sendCodeBySms()

        assertEquals("+39 ••• ••• ••12", sms.destinationHint)
        assertEquals(1, transport.requests.count { pathWithoutQuery(it.url) == "/appleauth/auth" })
    }

    @Test
    fun `security keys in the json auth options explain a sign in with no code route`() = runBlocking {
        val transport = ScriptedTransport(
            trustedDeviceCode = 404,
            authJson = """{"keyNames":["YubiKey"]}""",
        )
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })

        val error = runCatching { service.signIn(APPLE_ID, PASSWORD) }.exceptionOrNull() as AppleProtocolException

        assertEquals(AppleProtocolError.SECURITY_KEY_REQUIRED, error.error)
    }

    @Test
    fun `a trusted number is found in every shape Apple lists it`() = runBlocking {
        for (options in listOf(
            """{"trustedPhoneNumber":{"id":7,"obfuscatedNumber":"••34"}}""",
            """{"phoneNumberVerification":{"trustedPhoneNumber":{"id":7,"obfuscatedNumber":"••34"}}}""",
            """{"phoneNumberVerification":{"trustedPhoneNumbers":[{},{"id":7,"obfuscatedNumber":"••34"}]}}""",
            """{"trustedPhoneNumbers":[{"obfuscatedNumber":"no id"},{"id":7,"obfuscatedNumber":"••34"}]}""",
        )) {
            val transport = ScriptedTransport(trustedDeviceCode = 404, authJson = options)
            val signIn = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID }).signIn(APPLE_ID, PASSWORD)
            assertEquals(options, AppleSignInResult.RequiresTwoFactor(APPLE_ID, TwoFactorDelivery.SMS, "••34"), signIn)
        }
    }

    @Test
    fun `rate limited sign in is told apart from a wrong password`() = runBlocking {
        val service = AppleAuthenticationService(ScriptedTransport(initCode = 429), clientIdProvider = { CLIENT_ID })

        val error = runCatching { service.signIn(APPLE_ID, PASSWORD) }.exceptionOrNull() as AppleProtocolException

        assertEquals(AppleProtocolError.TOO_MANY_ATTEMPTS, error.error)
    }

    @Test
    fun `a trusted device code can be switched to a text message`() = runBlocking {
        val transport = ScriptedTransport(bootHtml = PHONE_BOOT_HTML)
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })

        val signIn = service.signIn(APPLE_ID, PASSWORD) as AppleSignInResult.RequiresTwoFactor
        assertEquals(TwoFactorDelivery.TRUSTED_DEVICE, signIn.delivery)
        assertTrue(signIn.smsAvailable)

        val sms = service.sendCodeBySms()
        assertEquals(AppleSignInResult.RequiresTwoFactor(APPLE_ID, TwoFactorDelivery.SMS, "+39 ••• ••• ••12"), sms)
        val request = transport.requests.last()
        assertEquals("PUT /appleauth/auth/verify/phone", "${request.method} ${pathWithoutQuery(request.url)}")
        assertTrue(request.body.orEmpty().contains("\"mode\":\"sms\""))

        service.submitTwoFactor("123456")
        assertTrue(transport.requests.any { pathWithoutQuery(it.url) == "/appleauth/auth/verify/phone/securitycode" })
    }

    @Test
    fun `text message is not offered without a trusted number`() = runBlocking {
        val service = AppleAuthenticationService(ScriptedTransport(), clientIdProvider = { CLIENT_ID })

        val signIn = service.signIn(APPLE_ID, PASSWORD) as AppleSignInResult.RequiresTwoFactor

        assertFalse(signIn.smsAvailable)
        val error = runCatching { service.sendCodeBySms() }.exceptionOrNull() as AppleProtocolException
        assertEquals(AppleProtocolError.UNSUPPORTED_TWO_FACTOR, error.error)
    }

    @Test
    fun `a session Apple no longer trusts renews by token login or reports null so sign in can start again`() = runBlocking {
        val untrusted = """{"dsInfo":{"dsid":"123456789","hsaVersion":2},"hsaTrustedBrowser":false,"webservices":{}}"""
        // Validation says 200 but untrusted; the token login still works.
        val renewing = ScriptedTransport(validateBody = untrusted)
        val renewed = AppleAuthenticationService(renewing, clientIdProvider = { CLIENT_ID }).restore(savedSession())
        assertTrue(renewed != null)
        assertEquals(
            listOf("POST /setup/ws/1/validate", "POST /setup/ws/1/accountLogin"),
            renewing.requests.map { "${it.method} ${pathWithoutQuery(it.url)}" },
        )
        // Both rejected: null (the account manager then shows the sign-in-again state), never an exception.
        for (transport in listOf(
            ScriptedTransport(validateBody = untrusted, accountLoginBody = untrusted),
            ScriptedTransport(validateCode = 401, accountLoginCode = 401),
            ScriptedTransport(validateCode = 403, accountLoginBody = untrusted),
        )) {
            assertEquals(null, AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID }).restore(savedSession()))
        }
    }

    @Test
    fun `a 421 from validation renews by token login and a second 421 reports null without retrying`() = runBlocking {
        val renewing = ScriptedTransport(validateCode = 421, validateBody = MISSING_WEBAUTH_TOKEN)
        val renewed = AppleAuthenticationService(renewing, clientIdProvider = { CLIENT_ID }).restore(savedSession())
        assertEquals("123456789", renewed?.dsid)
        assertEquals(
            listOf("POST /setup/ws/1/validate", "POST /setup/ws/1/accountLogin"),
            renewing.requests.map { "${it.method} ${pathWithoutQuery(it.url)}" },
        )

        val rejected = ScriptedTransport(
            validateCode = 421,
            validateBody = MISSING_WEBAUTH_TOKEN,
            accountLoginCode = 421,
            accountLoginBody = MISSING_WEBAUTH_TOKEN,
        )
        assertEquals(null, AppleAuthenticationService(rejected, clientIdProvider = { CLIENT_ID }).restore(savedSession()))
        assertEquals(
            listOf("POST /setup/ws/1/validate", "POST /setup/ws/1/accountLogin"),
            rejected.requests.map { "${it.method} ${pathWithoutQuery(it.url)}" },
        )
    }

    @Test
    fun `account services must be https with a host or the session is refused`() = runBlocking {
        for (url in listOf("http://p01-ckdatabasews.icloud.com", "https://", "//p01-ckdatabasews.icloud.com", "ftp://p01.icloud.com")) {
            val transport = ScriptedTransport(
                accountLoginBody = """{"dsInfo":{"dsid":"1","hsaVersion":2},"hsaTrustedBrowser":true,
                    "webservices":{"ckdatabasews":{"url":"$url"}}}""",
            )
            val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })
            service.signIn(APPLE_ID, PASSWORD)
            assertTrue(url, runCatching { service.submitTwoFactor("123456") }.isFailure)
        }
    }

    @Test
    fun `missing webservices after sign in gives a session without Photos, not a crash`() = runBlocking {
        for (body in listOf(
            """{"dsInfo":{"dsid":"1","hsaVersion":2,"hasUnreleasedOS":true},"hsaTrustedBrowser":true}""",
            """{"dsInfo":{"dsid":"1","hsaVersion":2,"hasUnreleasedOS":true},"hsaTrustedBrowser":true,"webservices":{}}""",
        )) {
            val service = AppleAuthenticationService(ScriptedTransport(accountLoginBody = body), clientIdProvider = { CLIENT_ID })
            service.signIn(APPLE_ID, PASSWORD)
            val snapshot = service.submitTwoFactor("123456")
            assertFalse(snapshot.webservices.containsKey("ckdatabasews"))
        }
    }

    private suspend fun submitCode(
        sms: Boolean,
        code: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): Result<AppleSessionSnapshot> {
        val transport = ScriptedTransport(
            bootHtml = if (sms) PHONE_BOOT_HTML else LEGACY_BOOT_HTML,
            securityCodeCode = code,
            securityCodeBody = body,
            securityCodeHeaders = headers,
        )
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })
        service.signIn(APPLE_ID, PASSWORD)
        if (sms) service.sendCodeBySms()
        return runCatching { service.submitTwoFactor("123456") }
    }

    private suspend fun assertCodeOutcome(
        code: Int,
        body: String,
        accepted: Boolean,
        error: AppleProtocolError? = null,
    ) {
        for (sms in listOf(false, true)) {
            val result = submitCode(sms, code, body)
            val label = "sms=$sms code=$code body=$body"
            if (accepted) {
                assertTrue(label, result.isSuccess)
            } else {
                val failure = result.exceptionOrNull() as AppleProtocolException
                assertEquals(label, error, failure.error)
            }
        }
    }

    @Test
    fun `409 with a valid security code is accepted on both code routes`() = runBlocking {
        assertCodeOutcome(409, """{"securityCode":{"code":"123456","valid":true}}""", accepted = true)
    }

    @Test
    fun `409 that does not report a valid code is a wrong code`() = runBlocking {
        val wrong = AppleProtocolError.INVALID_TWO_FACTOR_CODE
        assertCodeOutcome(409, """{"securityCode":{"valid":false}}""", accepted = false, error = wrong)
        assertCodeOutcome(409, """{"securityCode":"nope"}""", accepted = false, error = wrong)
        assertCodeOutcome(409, "{}", accepted = false, error = wrong)
        assertCodeOutcome(409, "[]", accepted = false, error = wrong)
        assertCodeOutcome(409, "", accepted = false, error = wrong)
        assertCodeOutcome(409, "not json", accepted = false, error = wrong)
    }

    @Test
    fun `200 and 204 are accepted`() = runBlocking {
        assertCodeOutcome(200, "{}", accepted = true)
        assertCodeOutcome(204, "", accepted = true)
    }

    @Test
    fun `400 and 401 are wrong codes`() = runBlocking {
        val wrong = AppleProtocolError.INVALID_TWO_FACTOR_CODE
        assertCodeOutcome(400, """{"securityCode":{"valid":true}}""", accepted = false, error = wrong)
        assertCodeOutcome(401, "{}", accepted = false, error = wrong)
    }

    @Test
    fun `429 on a code is too many attempts`() = runBlocking {
        assertCodeOutcome(429, "{}", accepted = false, error = AppleProtocolError.TOO_MANY_ATTEMPTS)
    }

    @Test
    fun `412 with a repair session accepts a text message code and goes on to trust the session`() = runBlocking {
        val transport = ScriptedTransport(
            bootHtml = PHONE_BOOT_HTML,
            securityCodeCode = 412,
            securityCodeBody = "",
            securityCodeHeaders = mapOf("x-apple-repair-session-token" to "repair-token"),
        )
        val service = AppleAuthenticationService(transport, clientIdProvider = { CLIENT_ID })
        service.signIn(APPLE_ID, PASSWORD)
        service.sendCodeBySms()

        val snapshot = service.submitTwoFactor("123456")

        assertEquals("123456789", snapshot.dsid)
        assertEquals(
            listOf(
                "POST /appleauth/auth/verify/phone/securitycode",
                "GET /appleauth/auth/2sv/trust",
                "POST /setup/ws/1/accountLogin",
            ),
            transport.requests.takeLast(3).map { "${it.method} ${pathWithoutQuery(it.url)}" },
        )
    }

    @Test
    fun `412 is a wrong code without a repair session or off the text message route`() = runBlocking {
        val wrong = AppleProtocolError.INVALID_TWO_FACTOR_CODE
        val repair = mapOf("x-apple-repair-session-token" to "repair-token")
        // The trusted-device route never takes a repair session as an accepted code.
        val trustedDevice = submitCode(sms = false, code = 412, body = "", headers = repair).exceptionOrNull()
        assertEquals(wrong, (trustedDevice as AppleProtocolException).error)
        for (headers in listOf(emptyMap(), mapOf("x-apple-repair-session-token" to " "))) {
            for (sms in listOf(false, true)) {
                val failure = submitCode(sms, 412, "{}", headers).exceptionOrNull() as AppleProtocolException
                assertEquals("sms=$sms headers=$headers", wrong, failure.error)
            }
        }
    }

    private class FakeBridge : TrustedDeviceBridgeClient {
        var startCount = 0
        var closeCount = 0
        var validatedCode: String? = null

        override suspend fun start(
            context: Hsa2BootContext,
            headers: Map<String, String>,
        ): TrustedDeviceBridgeState {
            assertTrue(context.supportsTrustedDeviceBridge)
            assertTrue(headers.containsKey("X-Apple-FD-Client-Info"))
            startCount += 1
            return TrustedDeviceBridgeState(
                connectionPath = "connection-$startCount",
                pushToken = "push-token",
                sessionId = "session-$startCount",
                socket = NoOpBridgeSocket(),
                topic = "com.apple.idmsauthwidget",
                sourceAppId = "1159",
                nextStep = "2",
                transactionId = "2300_282820214_S",
                salt = "c2FsdA==",
            )
        }

        override suspend fun validateCode(
            state: TrustedDeviceBridgeState,
            headers: Map<String, String>,
            code: String,
        ): Boolean {
            validatedCode = code
            return true
        }

        override fun close(state: TrustedDeviceBridgeState?) {
            if (state?.socket == null) return
            state.socket = null
            closeCount += 1
        }
    }

    private class NoOpBridgeSocket : BridgeSocket {
        override suspend fun readMessage(): ByteArray = error("Not used")
        override fun send(payload: ByteArray) = Unit
        override fun close() = Unit
    }

    private class ScriptedTransport(
        private val bootHtml: String = LEGACY_BOOT_HTML,
        private val bootCode: Int = 200,
        private val bootHeaders: Map<String, String> = emptyMap(),
        private val authJson: String = "{}",
        private val authTypeKey: String = "authType",
        private val validateBody: String = "{}",
        private val validateCode: Int = 200,
        private val accountLoginCode: Int = 200,
        private val initCode: Int = 200,
        private val completeBody: String? = null,
        private val trustedDeviceCode: Int = 200,
        private val securityCodeCode: Int = 200,
        private val securityCodeBody: String = "{}",
        private val securityCodeHeaders: Map<String, String> = emptyMap(),
        private val accountLoginBody: String? = null,
    ) : AppleHttpTransport {
        val requests = mutableListOf<AppleHttpRequest>()
        var clearCount = 0
        var restoredSession: AppleSessionSnapshot? = null

        override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse {
            requests += request
            val path = pathWithoutQuery(request.url)
            return when (path) {
                "/appleauth/auth/authorize/signin" -> response(200, "<html></html>")
                "/appleauth/auth/signin/init" -> response(
                    initCode,
                    """
                    {
                      "salt":"ABEiM0RVZneImaq7zN3u/w==",
                      "b":"$SERVER_PUBLIC_B",
                      "c":"challenge-id",
                      "iteration":2048,
                      "protocol":"s2k"
                    }
                    """.trimIndent(),
                )

                "/appleauth/auth/signin/complete" -> response(
                    409,
                    completeBody ?: "{\"$authTypeKey\":\"hsa2\"}",
                    mapOf(
                        "x-apple-id-account-country" to "IT",
                        "x-apple-id-session-id" to "session-id",
                        "x-apple-session-token" to "session-token",
                        "x-apple-twosv-trust-token" to "trust-token",
                        "scnt" to "scnt-value",
                        "x-apple-auth-attributes" to "auth-attributes",
                    ),
                )

                "/appleauth/auth" -> if (request.headers["Accept"] == "application/json") {
                    response(200, authJson)
                } else {
                    response(bootCode, bootHtml, bootHeaders)
                }
                "/setup/ws/1/validate" -> response(validateCode, validateBody)

                "/appleauth/auth/verify/trusteddevice" -> response(trustedDeviceCode, "{}")
                "/appleauth/auth/verify/trusteddevice/securitycode" ->
                    response(securityCodeCode, securityCodeBody, securityCodeHeaders)
                "/appleauth/auth/verify/phone" -> response(200, "{}")
                "/appleauth/auth/verify/phone/securitycode" -> response(securityCodeCode, securityCodeBody, securityCodeHeaders)
                "/appleauth/auth/2sv/trust" -> response(200, "{}")
                "/setup/ws/1/accountLogin" -> response(
                    accountLoginCode,
                    accountLoginBody ?: """
                    {
                      "dsInfo":{"dsid":"123456789","hsaVersion":2},
                      "hsaTrustedBrowser":true,
                      "webservices":{
                        "ckdatabasews":{"url":"https://p01-ckdatabasews.icloud.com"},
                        "photosupload":{"url":"https://p99-photosupload.icloud.com"}
                      }
                    }
                    """.trimIndent(),
                )

                else -> error("Unexpected request: ${request.method} ${request.url}")
            }
        }

        override suspend fun stream(url: String, output: OutputStream) = error("Not used")

        override fun snapshotCookies(): List<PersistedCookie> = listOf(
            PersistedCookie(
                name = "session-cookie",
                value = "cookie-value",
                domain = "icloud.com",
                path = "/",
                expiresAtEpochMillis = null,
                secure = true,
                httpOnly = true,
                hostOnly = false,
            ),
        )

        override fun restore(snapshot: AppleSessionSnapshot) {
            restoredSession = snapshot
        }

        override fun clear() {
            clearCount += 1
        }

        private fun response(code: Int, body: String, headers: Map<String, String> = emptyMap()) = AppleHttpResponse(
            code = code,
            headers = headers,
            body = body,
        )
    }

    private companion object {
        const val APPLE_ID = "luca@example.com"
        const val PASSWORD = "correct horse battery staple"
        const val CLIENT_ID = "test-client-id"
        const val AUTH_HEADERS = "Content-Type=application/json, " +
            "X-Apple-OAuth-Client-Id=d39ba9916b7251055b22c7f910e2ea796ee65e98b2ddecea8f5dde8d9d1a815d, " +
            "X-Apple-OAuth-Client-Type=firstPartyAuth, X-Apple-OAuth-Redirect-URI=https://www.icloud.com, " +
            "X-Apple-OAuth-Require-Grant-Code=true, X-Apple-OAuth-Response-Mode=web_message, " +
            "X-Apple-OAuth-Response-Type=code, " +
            "X-Apple-Widget-Key=d39ba9916b7251055b22c7f910e2ea796ee65e98b2ddecea8f5dde8d9d1a815d, " +
            "X-Apple-FD-Client-Info={\"U\":\"Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, " +
            "like Gecko) Version/18.3.1 Safari/605.1.15\",\"L\":\"en-US\",\"Z\":\"GMT+00:00\",\"V\":\"1.1\",\"F\":\"\"}, " +
            "Referer=https://idmsa.apple.com, X-Apple-OAuth-State=test-client-id, X-Apple-Frame-Id=test-client-id"
        const val SESSION_HEADERS = "scnt=scnt-value, X-Apple-ID-Session-Id=session-id, X-Apple-Auth-Attributes=auth-attributes"
        val TRUSTED_DEVICE_WIRE = """
            GET https://idmsa.apple.com/appleauth/auth/authorize/signin?frame_id=test-client-id&skVersion=7&iframeid=test-client-id&client_id=d39ba9916b7251055b22c7f910e2ea796ee65e98b2ddecea8f5dde8d9d1a815d&response_type=code&redirect_uri=https%3A%2F%2Fwww.icloud.com&response_mode=web_message&state=test-client-id&authVersion=latest
              {Accept=application/json, text/javascript, AUTH}
              null
            POST https://idmsa.apple.com/appleauth/auth/signin/init
              {Accept=application/json, text/javascript, AUTH}
              {"a":"…","accountName":"luca@example.com","protocols":["s2k","s2k_fo"]}
            POST https://idmsa.apple.com/appleauth/auth/signin/complete?isRememberMeEnabled=true
              {Accept=application/json, text/javascript, AUTH}
              {"accountName":"luca@example.com","c":"challenge-id","m1":"…","m2":"…","rememberMe":true,"trustTokens":[]}
            GET https://idmsa.apple.com/appleauth/auth
              {Accept=text/html, AUTH, SESSION}
              null
            GET https://idmsa.apple.com/appleauth/auth
              {Accept=application/json, AUTH, SESSION}
              null
            GET https://idmsa.apple.com/appleauth/auth/verify/trusteddevice
              {Accept=application/json, text/javascript, AUTH, SESSION}
              null
            GET https://idmsa.apple.com/appleauth/auth/verify/trusteddevice
              {Accept=application/json, text/javascript, AUTH, SESSION}
              null
            POST https://idmsa.apple.com/appleauth/auth/verify/trusteddevice/securitycode
              {Accept=application/json, text/javascript, AUTH, SESSION}
              {"securityCode":{"code":"123456"}}
            GET https://idmsa.apple.com/appleauth/auth/2sv/trust
              {Accept=application/json, text/javascript, AUTH, SESSION}
              null
            POST https://setup.icloud.com/setup/ws/1/accountLogin?clientBuildNumber=2534Project66&clientMasteringNumber=2534B22&clientId=test-client-id
              {Content-Type=application/json}
              {"accountCountryCode":"IT","dsWebAuthToken":"session-token","extended_login":true,"trustToken":"trust-token"}
        """.trimIndent()
        val SMS_WIRE = """
            GET https://idmsa.apple.com/appleauth/auth/authorize/signin?frame_id=test-client-id&skVersion=7&iframeid=test-client-id&client_id=d39ba9916b7251055b22c7f910e2ea796ee65e98b2ddecea8f5dde8d9d1a815d&response_type=code&redirect_uri=https%3A%2F%2Fwww.icloud.com&response_mode=web_message&state=test-client-id&authVersion=latest
              {Accept=application/json, text/javascript, AUTH}
              null
            POST https://idmsa.apple.com/appleauth/auth/signin/init
              {Accept=application/json, text/javascript, AUTH}
              {"a":"…","accountName":"luca@example.com","protocols":["s2k","s2k_fo"]}
            POST https://idmsa.apple.com/appleauth/auth/signin/complete?isRememberMeEnabled=true
              {Accept=application/json, text/javascript, AUTH}
              {"accountName":"luca@example.com","c":"challenge-id","m1":"…","m2":"…","rememberMe":true,"trustTokens":[]}
            GET https://idmsa.apple.com/appleauth/auth
              {Accept=text/html, AUTH, SESSION}
              null
            GET https://idmsa.apple.com/appleauth/auth
              {Accept=application/json, AUTH, SESSION}
              null
            GET https://idmsa.apple.com/appleauth/auth/verify/trusteddevice
              {Accept=application/json, text/javascript, AUTH, SESSION}
              null
            PUT https://idmsa.apple.com/appleauth/auth/verify/phone
              {Accept=application/json, text/javascript, AUTH, SESSION}
              {"phoneNumber":{"id":"7"},"mode":"sms"}
            PUT https://idmsa.apple.com/appleauth/auth/verify/phone
              {Accept=application/json, text/javascript, AUTH, SESSION}
              {"phoneNumber":{"id":"7"},"mode":"sms"}
            POST https://idmsa.apple.com/appleauth/auth/verify/phone/securitycode
              {Accept=application/json, text/javascript, AUTH, SESSION}
              {"phoneNumber":{"id":"7"},"securityCode":{"code":"654321"},"mode":"sms"}
            GET https://idmsa.apple.com/appleauth/auth/2sv/trust
              {Accept=application/json, text/javascript, AUTH, SESSION}
              null
            POST https://setup.icloud.com/setup/ws/1/accountLogin?clientBuildNumber=2534Project66&clientMasteringNumber=2534B22&clientId=test-client-id
              {Content-Type=application/json}
              {"accountCountryCode":"IT","dsWebAuthToken":"session-token","extended_login":true,"trustToken":"trust-token"}
        """.trimIndent()
        const val SECURITY_KEY_BODY = "{\"authType\":\"hsa2\",\"fsaChallenge\":{\"challenge\":\"abc\"},\"keyNames\":[\"YubiKey\"]}"
        const val SERVER_PUBLIC_B = "rGvbQTJKmpvxZt5eE4lYL69ytmUZh+4H/DGSlD21YFCjcynLtKCZ7YGT4HV3Z6E91SMSq0sDMQ3Nf0ip2gT9UOgIOWntt2ewz2CVF5oWOrNmGgX71fqq6CkYqZYvC5O4Vfl5k+yXXuqoDXQK2/T/dHNZ0EHVwz6nHSgeRGsUdzvKl7Q6I/uAFna9IHpDbGSB8dK5B4cXRhpbnTLmiPh3SFRFI7UksNV9Xqd6J3XS7PoDLPvb9S+zeGFgJ5AE5Xrmr4dOcwPOUymczAQce8MI2CpWmPOo0MOCca41+Onb+7aUtcgD2J965DXeI21SX1R1m2XjcvzWjvIPpxEflu8yXg=="
        val LEGACY_BOOT_HTML = """
            <html>
              <script class="boot_args" type="application/json">
                {"direct":{"authInitialRoute":"auth/verify/trusteddevice","hasTrustedDevices":true,"twoSV":{}}}
              </script>
            </html>
        """.trimIndent()
        val PHONE_BOOT_HTML = """
            <html>
              <script class="boot_args" type="application/json">
                {"direct":{"authInitialRoute":"auth/verify/trusteddevice","hasTrustedDevices":true,"twoSV":{
                  "phoneNumberVerification":{"trustedPhoneNumber":{"id":1,"numberWithDialCode":"+39 ••• ••• ••12"}}}}}
              </script>
            </html>
        """.trimIndent()
        const val MISSING_WEBAUTH_TOKEN = """{"success":false,"error":"Missing X-APPLE-WEBAUTH-TOKEN cookie"}"""
        const val PHONE_VERIFICATION =
            "\"phoneNumberVerification\":{\"trustedPhoneNumber\":{\"id\":1,\"numberWithDialCode\":\"+39 ••• ••• ••12\"}}"
        val BRIDGE_BOOT_HTML = """
            <html>
              <script type="application/json" class="boot_args">
                {
                  "direct": {
                    "authInitialRoute": "auth/bridge/step",
                    "hasTrustedDevices": true,
                    "twoSV": {
                      "sourceAppId": 1159,
                      "authFactors": ["web_piggybacking", "sms"],
                      "bridgeInitiateData": {
                        "apnsTopic": "com.apple.idmsauthwidget",
                        "apnsEnvironment": "prod",
                        "webSocketUrl": "websocket.push.apple.com"
                      }
                    }
                  }
                }
              </script>
            </html>
        """.trimIndent()

        fun pathWithoutQuery(url: String): String = java.net.URI(url).path

        fun savedSession() = AppleSessionSnapshot(
            accountName = APPLE_ID,
            clientId = "saved-client-id",
            accountCountryCode = "IT",
            sessionId = "saved-session-id",
            sessionToken = "saved-session-token",
            trustToken = "saved-trust-token",
            dsid = "123456789",
            webservices = mapOf("ckdatabasews" to "https://p01-ckdatabasews.icloud.com"),
            cookies = emptyList(),
        )
    }
}
