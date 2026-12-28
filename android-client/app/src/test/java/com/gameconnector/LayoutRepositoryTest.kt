package com.gameconnector

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gameconnector.companion.CompanionClient
import com.gameconnector.gamepad.*
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LayoutRepositoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val templates by lazy { LayoutTemplates.read(context) }
    private val server = MockWebServer()
    private val api by lazy {
        CompanionClient(OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/api/v1/health") {
                assertNull(req.header("Authorization"))
                reply(req, """{"status":"ok","hostId":"$hostId"}""")
            } else {
                val url = server.url(req.url.encodedPath).newBuilder().encodedQuery(req.url.encodedQuery).build()
                chain.proceed(req.newBuilder().url(url).build())
            }
        }.build())
    }
    private val base by lazy { templates.forGame("game", "preset_longshot_default") }
    private fun repo(online: Boolean = true) = LayoutRepository(temp.root, hostId, "game",
        "preset_longshot_default", templates, if (online) session() else null, api)
    @Before fun start() = server.start()
    @After fun close() = server.shutdown()
    private fun response(value: ControllerLayout) = server.enqueue(MockResponse().setBody(LayoutCodec.encode(value).toString()))
    private fun failWith(code: Int) = server.enqueue(MockResponse().setResponseCode(code).setBody("{}"))
    private fun request(method: String, query: String = ""): String {
        val r = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(method,r.method)
        assertEquals("/api/v1/layouts/game$query", r.path)
        assertEquals("Bearer $secret",r.getHeader("Authorization"))
        return r.body.readUtf8()
    }
    private fun revision(body: String) = JsonParser.parseString(body).asJsonObject["updatedAt"].asLong

    @Test fun fourTemplatesAndOptionalFieldsRoundTrip() {
        val source = context.assets.open("gameconnector-presets.json").bufferedReader().use { it.readText() }
        val raw = JsonParser.parseString(source).asJsonArray
        assertEquals(listOf(13, 14, 5, 15), templates.all.map { it.controls.size })
        templates.all.forEachIndexed { i, t -> assertEquals(raw[i], LayoutCodec.encode(t)) }
        val custom = base.copy(name = "自定", controls = base.controls + button("HOME",.4,Press.TURBO).copy(opacity=.35))
        assertEquals(custom, LayoutCodec.decode(LayoutCodec.encode(custom)))
        assertEquals("preset_longshot_default", base.layoutId)
    }

    @Test fun badPayloadsNeverReplaceValidState() {
        val raw = LayoutCodec.encode(base)
        val invalid = listOf(raw.deepCopy().apply { addProperty("unknown",true) },
            raw.deepCopy().apply { remove("version") }, raw.deepCopy().apply { addProperty("updatedAt","1000") },
            raw.deepCopy().apply { getAsJsonArray("controls")[1].asJsonObject.remove("type") },
            raw.deepCopy().apply { getAsJsonArray("controls")[0].asJsonObject.addProperty("width",1.01) },
            raw.deepCopy().apply { getAsJsonArray("controls").add(getAsJsonArray("controls")[1]) })
        invalid.forEach { bad -> assertThrows(IllegalArgumentException::class.java) { LayoutCodec.decode(bad) } }
        val value = base.copy(updatedAt = 1798222800000)
        response(value)
        assertEquals(value,repo().load().layout)
        server.enqueue(MockResponse().setBody(invalid.first().toString()))
        assertEquals(value,repo().load().layout)
        assertEquals(value,repo(false).cached())
    }

    @Test fun offlineDraftPersistsBeforePutAndRetriesWithOriginalRevision() {
        assertEquals(base, repo(false).load().layout)
        val edit = base.copy(name = "手机", updatedAt = 1798222800000)
        assertEquals(SyncStatus.PENDING,repo(false).save(edit).status)
        assertEquals(edit,repo(false).load().layout)
        response(base.copy(updatedAt=edit.updatedAt))
        val returned = edit.copy(updatedAt=edit.updatedAt+1)
        response(returned)
        assertEquals(returned,repo().load().layout)
        request("GET")
        assertEquals(edit.updatedAt,revision(request("PUT")))
        assertEquals(returned,repo(false).cached())
        assertEquals(2,server.requestCount)
    }

    @Test fun conflictPreservesDraftThenPullsLatest() {
        val edit = base.copy(name="未同步",updatedAt=100)
        failWith(409)
        assertEquals(SyncStatus.CONFLICT,repo().save(edit).status)
        assertEquals(100L,revision(request("PUT")))
        assertEquals(edit,repo(false).cached())
        val remote = base.copy(name="PC",updatedAt=101)
        response(remote)
        assertEquals(SyncStatus.CONFLICT,repo().load().status)
        assertEquals(edit,repo(false).cached())
        response(remote)
        assertEquals(remote,repo().pull().layout)
        assertEquals(remote,repo(false).cached())
    }

    @Test fun explicitOverwriteFetchesLatestAndStillDetectsNewRace() {
        val edit = base.copy(name="修改",updatedAt=5)
        failWith(409)
        repo().save(edit)
        request("PUT")
        response(base.copy(updatedAt=7))
        failWith(409)
        assertEquals(SyncStatus.CONFLICT,repo().overwrite().status)
        request("GET")
        assertEquals(7L,revision(request("PUT")))
        response(base.copy(updatedAt=8))
        response(edit.copy(updatedAt=9))
        assertEquals(9L,repo().overwrite().layout.updatedAt)
        request("GET")
        assertEquals(8L,revision(request("PUT")))
        assertEquals(9L,repo(false).cached().updatedAt)
    }

    @Test fun restoreUsesConditionalDeleteAndRemovesLocalOverride() {
        failWith(409)
        assertEquals(SyncStatus.CONFLICT,repo().reset(15).status)
        request("DELETE","?updatedAt=15")
        response(base.copy(updatedAt=20))
        server.enqueue(MockResponse().setResponseCode(204))
        response(base)
        assertEquals(base,repo().overwrite().layout)
        request("GET")
        request("DELETE","?updatedAt=20")
        request("GET")
        assertFalse(temp.root.resolve("layouts/$hostId/game.json").exists())
        assertEquals(base,repo(false).cached())
    }

    @Test fun revokedDeviceHasNoSilentDataLoss() {
        failWith(401)
        val edit = base.copy(name="待授权")
        assertEquals(SyncStatus.AUTH,repo().save(edit).status)
        assertEquals(edit,repo(false).cached())
    }
}
