package ai.antigem.data.remote.core.hubws

import exa.language_server_pb.ClientTrajectoryVerbosity
import exa.language_server_pb.FetchAvailableModelsResponse
import exa.language_server_pb.GetAvailableModelsResponse
import exa.language_server_pb.GetCascadeTrajectoryStepsRequest
import exa.language_server_pb.HeartbeatResponse
import exa.language_server_pb.LanguageServer_ClientTrajectoryVerbosity
import exa.language_server_pb.ModelTier
import exa.language_server_pb.StreamAgentStateUpdatesRequest
import exa.language_server_pb.Timestamp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * The proto3 JSON codec of the hub's WebSocket transport: the hub's formats (Go protojson, agy 1.5.20), enum names that
 * differ in the app's proto, unknown keys, maps and escapes.
 */
class HubProtoJsonTest {

    @Test
    fun scalarsAndWellKnownTypes() {
        val ts = HubProtoJson.decode(Timestamp.ADAPTER, "\"2026-11-29T12:52:37.696495136Z\"")
        assertEquals(Timestamp(seconds = 1795956757L, nanos = 696495136), ts)
        assertEquals("\"2026-11-29T12:52:37.696495136Z\"", HubProtoJson.encode(Timestamp.ADAPTER, ts))
        assertEquals("\"2026-11-29T12:52:37.696Z\"", HubProtoJson.encode(Timestamp.ADAPTER, Timestamp(1795956757L, 696_000_000)))
        assertEquals("\"2026-11-29T12:52:37Z\"", HubProtoJson.encode(Timestamp.ADAPTER, Timestamp(1795956757L, 0)))
        // an offset is accepted
        assertEquals(Timestamp(1795956757L, 0), HubProtoJson.decode(Timestamp.ADAPTER, "\"2026-11-29T18:37:37+05:45\""))

        assertEquals("\"1.500s\"", HubProtoJson.formatDuration(1, 500_000_000).let { "\"$it\"" })
        assertEquals("-0.000001s", HubProtoJson.formatDuration(0, -1000))
        assertEquals(-1L to -500_000_000, HubProtoJson.parseDuration("-1.5s"))

        // int64 as strings (and numbers accepted), enums sent as numbers, unknown keys skipped
        val req = GetCascadeTrajectoryStepsRequest(cascade_id = "c", step_offset = 830, verbosity = LanguageServer_ClientTrajectoryVerbosity.LANGUAGESERVER_CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_PROD_UI)
        val json = HubProtoJson.encode(GetCascadeTrajectoryStepsRequest.ADAPTER, req)
        assertEquals("{\"cascadeId\":\"c\",\"stepOffset\":830,\"verbosity\":2}", json)
        assertEquals(req, HubProtoJson.decode(GetCascadeTrajectoryStepsRequest.ADAPTER, "{\"cascadeId\":\"c\",\"unknownKey\":{\"x\":[1,2]},\"stepOffset\":\"830\",\"verbosity\":\"CLIENT_TRAJECTORY_VERBOSITY_PROD_UI\"}"))
        // our prefixed constant name works too, an unknown name is the default (no crash)
        val r2 = HubProtoJson.decode(StreamAgentStateUpdatesRequest.ADAPTER, "{\"trajectoryVerbosity\":\"NOT_A_VERBOSITY\",\"conversationId\":\"x\"}")
        assertEquals(ClientTrajectoryVerbosity.CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED, r2.trajectory_verbosity)
        assertEquals("x", r2.conversation_id)
    }

    @Test
    fun enumHubNames() {
        val info = HubProtoSchema.enumOf(ModelTier::class.java)
        assertEquals(ModelTier.MODELTIER_MODEL_TIER_FLASH.value, info.byName["MODEL_TIER_FLASH"])
        assertEquals("MODEL_TIER_FLASH", info.hubName[ModelTier.MODELTIER_MODEL_TIER_FLASH.value])
    }

    @Test
    fun heartbeatRoundTrip() {
        val r = HubProtoJson.decode(HeartbeatResponse.ADAPTER, "{\"lastExtensionHeartbeat\":\"2026-11-29T12:52:37.696495136Z\"}")
        assertEquals(1795956757L, r.last_extension_heartbeat?.seconds)
        assertEquals("{}", HubProtoJson.encode(HeartbeatResponse.ADAPTER, HubProtoJson.decode(HeartbeatResponse.ADAPTER, "null")))
    }

    @Test
    fun mapsAndEscapes() {
        val json = "{\"response\":{\"models\":{\"m\\u00e9\\n\\\"x\":{\"displayName\":\"A \\ud83d\\ude00 b\"}}}}"
        val m = HubProtoJson.decode(GetAvailableModelsResponse.ADAPTER, json)
        val details = m.response!!.models["mé\n\"x"]
        assertEquals("A 😀 b", details?.display_name)
        val back = Json.parseToJsonElement(HubProtoJson.encode(GetAvailableModelsResponse.ADAPTER, m))
        assertEquals("A 😀 b", back.jsonObject["response"]!!.jsonObject["models"]!!.jsonObject["mé\n\"x"]!!.jsonObject["displayName"]!!.jsonPrimitive.content)
        // a malformed payload fails with an IOException, not a crash
        try { HubProtoJson.decode(FetchAvailableModelsResponse.ADAPTER, "{\"models\":{\"a\":"); fail("no error") } catch (_: java.io.IOException) {}
    }
}
