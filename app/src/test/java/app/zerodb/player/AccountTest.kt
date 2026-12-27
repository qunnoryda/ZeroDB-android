package app.zerodb.player

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class AccountTest {
    private class Memory : Secrets {
        var data: String? = null
        override fun read() = data
        override fun write(value: String) { data = value }
        override fun clear() { data = null }
    }

    private val session = """{"access_token":"sample","refresh_token":"rotated","expires_in":120,
        "user":{"id":"u","email":"a@example.invalid","user_metadata":{"name":"Alice"}}}"""
    private val refresh = Memory()
    private val pending = Memory()
    private var time = 20L
    private val requests = mutableListOf<Request>()
    private val responses = ArrayDeque<Pair<Int, String>>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests.add(request)
        val (status, json) = responses.removeFirst()
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
            .message("test").body(json.toResponseBody()).build()
    }.build()
    private val owner = Memory()
    private fun repository() = AccountRepository(Supabase(client), refresh, pending, owner) { time }

    @Test fun offlineOwnerRequiresSameEncryptedSession() {
        refresh.write("legacy")
        assertNull(repository().localAccount())
        responses.add(200 to session)
        repository().restore()
        assertEquals(LocalAccount("u", null), repository().localAccount())
        refresh.write("different")
        assertNull(repository().localAccount())
        refresh.clear()
        assertNull(repository().localAccount())
    }
    private fun body(request: Request) = Buffer().also { request.body!!.writeTo(it) }.readUtf8()

    @Test fun desktopSessionAndProfileFixtures() {
        val user = parseSession(session, 100)
        assertEquals(220L, user.expiry)
        assertEquals("Alice", parseProfile("[]", user).name)
        val profile = parseProfile("""[{"display_name":"Анна","avatar_path":"u/avatar-1.png","other":1}]""", user)
        assertEquals(Profile("Анна", "u/avatar-1.png"), profile)
        for (path in listOf("other/avatar.png", "u/../file.png", "u/%2e%2e.png", "https://example.invalid")) {
            assertNull(parseProfile("""[{"avatar_path":"$path"}]""", user).avatarPath)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseSession("""{"user":{"id":"u"},"access_token":"x"}""", 100)
        }
    }

    @Test fun pkceMatchesRfc7636AndRejectsOtherRedirects() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        assertEquals("abc-123", Pkce.code("zerodb://auth-callback?code=abc-123#"))
        for (bad in listOf("zerodb://other?code=a", "zerodb://auth-callback/other?code=a",
            "zerodb://user@auth-callback?code=a", "zerodb://auth-callback?code=a&code=b",
            "zerodb://auth-callback?code=a#access_token=bad", "zerodb://auth-callback?error=denied")) {
            assertNull(Pkce.code(bad))
        }
    }

    @Test fun coldCallbackConsumesVerifierOnce() {
        val address = repository().authorize(Provider.GitHub)
        val verifier = pending.data!!.substringAfter(':').substringBefore(':')
        assertTrue(address.contains("code_challenge=" + Pkce.challenge(verifier)))
        assertTrue(address.contains("redirect_to=zerodb%3A%2F%2Fauth-callback"))
        assertFalse(address.contains(verifier))
        responses.add(200 to session)
        val raw = "zerodb://auth-callback?code=abc"
        assertEquals("github", repository().callback(raw).signInProvider)
        assertEquals("grant_type=pkce", requests.single().url.query)
        assertTrue(body(requests.single()).contains(verifier))
        assertThrows(InvalidCallback::class.java) { repository().callback(raw) }
        repository().authorize(Provider.Google)
        time += 901
        assertThrows(InvalidCallback::class.java) { repository().callback(raw) }
        assertEquals(1, requests.size)
    }

    @Test fun loginMethodSurvivesColdRefreshForLinkedAccounts() {
        val linkedSession = checkNotNull(javaClass.getResource("/account/linked-session.json")).readText()
        assertEquals("google", parseSession(linkedSession, 100).signInProvider)
        assertNull(parseSession(session, 100).signInProvider)

        repository().authorize(Provider.GitHub)
        responses.add(200 to linkedSession)
        val signedIn = repository().callback("zerodb://auth-callback?code=abc")
        assertEquals("github", signedIn.signInProvider)
        assertEquals(LocalAccount("u", "github"), repository().localAccount())

        responses.add(200 to linkedSession)
        assertEquals("github", repository().restore()?.signInProvider)

        responses.add(200 to linkedSession)
        assertEquals("email", repository().login("alice@example.invalid", "fixture").signInProvider)
    }

    @Test fun passwordLoginAuthenticatedProfileAndLocalLogout() {
        val store = repository()
        responses.add(200 to session)
        responses.add(200 to """[{"avatar_path":"u/avatar-1.png"}]""")
        responses.add(200 to "image")
        responses.add(204 to "")
        val user = store.login(" a@example.invalid ", "fixture")
        val profile = store.profile(user)
        store.avatar(user, profile)
        assertEquals("rotated", refresh.data)
        assertTrue(store.logout())
        assertNull(refresh.data)
        assertEquals("grant_type=password", requests[0].url.query)
        assertNull(requests[0].header("Authorization"))
        assertEquals("/rest/v1/profiles", requests[1].url.encodedPath)
        assertEquals("/storage/v1/object/authenticated/avatars/u/avatar-1.png", requests[2].url.encodedPath)
        assertEquals("Bearer sample", requests[2].header("Authorization"))
        assertEquals("scope=local", requests[3].url.query)
    }

    @Test fun newAvatarIsStoredBeforeTheOldOneIsDeleted() {
        val user = parseSession(session, 100)
        responses.add(200 to """[{"display_name":"Анна","avatar_path":"u/avatar-1.png"}]""")
        responses.add(200 to """{"Key":"avatars/u/avatar-20.png"}""")
        responses.add(201 to "")
        // The old file is no longer needed, a failure to delete it is not a failure of the change.
        responses.add(500 to "{}")
        repository().changeAvatar(user, "PNG".toByteArray())
        assertEquals(listOf("GET", "POST", "POST", "DELETE"), requests.map { it.method })
        assertEquals("/storage/v1/object/avatars/u/avatar-20.png", requests[1].url.encodedPath)
        assertEquals("image/png", requests[1].body!!.contentType().toString())
        assertEquals("PNG", body(requests[1]))
        assertEquals("on_conflict=user_id", requests[2].url.query)
        assertEquals("resolution=merge-duplicates,return=minimal", requests[2].header("Prefer"))
        assertEquals("""{"avatar_path":"u/avatar-20.png"}""", body(requests[2]))
        assertEquals("/storage/v1/object/avatars/u/avatar-1.png", requests[3].url.encodedPath)
        assertTrue(requests.all { it.header("Authorization") == "Bearer sample" })
    }

    @Test fun failedUploadKeepsTheOldAvatar() {
        responses.add(200 to """[{"avatar_path":"u/avatar-1.png"}]""")
        responses.add(413 to "{}")
        assertThrows(HttpFailure::class.java) { repository().changeAvatar(parseSession(session, 100), "PNG".toByteArray()) }
        assertEquals(listOf("GET", "POST"), requests.map { it.method })
    }

    @Test fun removedAvatarIsClearedInTheProfile() {
        responses.add(200 to """[{"avatar_path":"u/avatar-1.png"}]""")
        responses.add(201 to "")
        responses.add(200 to "{}")
        repository().changeAvatar(parseSession(session, 100), null)
        assertEquals("""{"avatar_path":null}""", body(requests[1]))
        assertEquals("DELETE", requests[2].method)
    }

    @Test fun renameSendsOnlyTheNameAndAnEmptyOneFallsBack() {
        val user = parseSession(session, 100)
        responses.add(201 to "")
        responses.add(201 to "")
        assertEquals("Анна", repository().rename(user, " Анна "))
        assertEquals("""{"display_name":"Анна"}""", body(requests[0]))
        assertEquals("Alice", repository().rename(user, "  "))
        assertEquals("""{"display_name":""}""", body(requests[1]))
    }

    @Test fun refreshRotatesAndSurvivesTemporaryFailure() {
        refresh.write("old")
        responses.add(503 to "{}")
        responses.add(200 to session)
        responses.add(400 to """{"error_code":"refresh_token_not_found"}""")
        assertThrows(HttpFailure::class.java) { repository().restore() }
        assertEquals("old", refresh.data)
        repository().restore()
        assertEquals("rotated", refresh.data)
        assertThrows(SessionExpired::class.java) { repository().restore() }
        assertNull(refresh.data)
        assertTrue(body(requests.last()).contains("rotated"))
    }
}
