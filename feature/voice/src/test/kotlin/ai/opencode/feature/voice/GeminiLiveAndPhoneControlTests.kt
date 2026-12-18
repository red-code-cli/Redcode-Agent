package ai.opencode.feature.voice

import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.voice.phonecontrol.JarvisScreenOcr
import ai.opencode.feature.voice.phonecontrol.OcrTextBox
import ai.opencode.feature.voice.phonecontrol.PhoneActionSerializer
import ai.opencode.feature.voice.phonecontrol.PhoneAgentLoopStateStore
import ai.opencode.feature.voice.phonecontrol.PhoneControlAgentLoop
import ai.opencode.feature.voice.phonecontrol.PhoneControlAppsAndMediaEngine
import ai.opencode.feature.voice.phonecontrol.PhoneControlCallSmsEngine
import ai.opencode.feature.voice.phonecontrol.PhoneControlSharedKeys
import ai.opencode.feature.voice.phonecontrol.PhoneControlToolRegistry
import ai.opencode.feature.voice.phonecontrol.RedcodeNotificationListenerService
import ai.opencode.feature.voice.phonecontrol.latestAgentReplyFromTranscript
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Unit tests for Gemini Live 3.8 protocol extensions, Phone Control tools, Agent Loop & OTP parsing. */
class GeminiLiveAndPhoneControlTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun geminiLive38SetupHandlesExtendedThinkingAndNonBlockingBehavior() {
        val baseConfig = GeminiLiveSessionConfig.from(
            RealtimeSessionConfig(
                engine = VoiceEngine.geminiLive,
                model = GeminiLiveSessionConfig.defaultModel,
                voice = CallVoice.zephyr,
                instructions = "Control phone safely.",
                tools = listOf(VoiceInstructions.delegateTool, VoiceInstructions.endCallTool),
            ),
        )
        val baseSetup = baseConfig.setupBody as JsonObject
        val baseGeneration = baseSetup["generationConfig"] as JsonObject
        assertFalse("Standard Gemini Live 3.8 omits thinkingConfig unless extended thinking model", baseGeneration.containsKey("thinkingConfig"))
        assertTrue(baseSetup.containsKey("contextWindowCompression"))
        assertTrue(baseSetup.containsKey("sessionResumption"))

        val thinkingConfig = GeminiLiveSessionConfig.from(
            RealtimeSessionConfig(
                engine = VoiceEngine.geminiLiveThinking,
                model = GeminiLiveSessionConfig.extendedThinkingModel,
                voice = CallVoice.aoede,
                instructions = "Plan steps carefully.",
                tools = PhoneControlToolRegistry.activeTools(),
                geminiThinkingLevel = "high",
            ),
        ).copy(resumptionHandle = "resume_abc")
        assertEquals("models/gemini-3.8-live-extended-thinking", thinkingConfig.modelResourceName)
        assertTrue(thinkingConfig.supportsExtendedThinking)
        val thinkingSetup = thinkingConfig.setupBody as JsonObject
        val thinkingGen = thinkingSetup["generationConfig"] as JsonObject
        val tc = thinkingGen["thinkingConfig"] as? JsonObject
        assertNotNull(tc)
        assertEquals(JsonPrimitive("high"), tc?.get("thinkingLevel"))
        val resumption = thinkingSetup["sessionResumption"] as? JsonObject
        assertEquals(JsonPrimitive("resume_abc"), resumption?.get("handle"))

        val decl = GeminiLiveSessionConfig.toolDeclarationJSON(VoiceInstructions.delegateTool, nonBlocking = true) as JsonObject
        assertEquals(JsonPrimitive("NON_BLOCKING"), decl["behavior"])
    }

    @Test fun geminiLiveProtocolEncodesVideoFramesAndDecodesInteractionStatus() {
        val frame = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02)
        val videoCmd = GeminiLiveCommand.RealtimeInputVideo(frame)
        val videoJson = VoiceWireJson.parseToJsonElement(videoCmd.encoded().decodeToString()) as JsonObject
        val realtimeInput = videoJson["realtimeInput"] as JsonObject
        val video = realtimeInput["video"] as JsonObject
        assertEquals(JsonPrimitive("image/jpeg"), video["mimeType"])

        val statusBytes = """{"serverContent":{"interactionStatus":"INTERRUPTED"}}""".toByteArray()
        val decodedStatus = GeminiLiveServerEvent.decodeAll(statusBytes)
        assertTrue(decodedStatus.contains(GeminiLiveServerEvent.InteractionStatusChanged("INTERRUPTED")))

        val resumeBytes = """{"sessionResumptionUpdate":{"newHandle":"h_99","resumable":true}}""".toByteArray()
        val decodedResume = GeminiLiveServerEvent.decodeAll(resumeBytes)
        assertTrue(decodedResume.contains(GeminiLiveServerEvent.SessionResumptionUpdated("h_99", true)))
    }

    @Test fun voicePreviewExtractsGeminiPCMAndWrapsWavHeader() {
        val pcm = byteArrayOf(10, 20, 30, 40, 50, 60)
        val encoded = java.util.Base64.getEncoder().encodeToString(pcm)
        val payload = """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$encoded"}}]}}]}""".toByteArray()
        val wav = VoicePreviewRequest.extractWavAudio(payload)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        assertEquals("WAVE", wav.copyOfRange(8, 12).decodeToString())
        assertEquals("data", wav.copyOfRange(36, 40).decodeToString())
    }

    @Test fun phoneControlSettingsAndVoiceDefaultsStartEnabled() {
        SpeechTestShared().run {
            assertTrue(shared(SharedKeys.voiceModeEnabled).value)
            assertTrue(shared(SharedKeys.raiseToTalk).value)
            assertTrue(shared(PhoneControlSharedKeys.phoneControlEnabled).value)
            assertTrue(shared(PhoneControlSharedKeys.accessibilityControlEnabled).value)
            assertTrue(shared(PhoneControlSharedKeys.callsMessagesEnabled).value)
            assertTrue(shared(PhoneControlSharedKeys.notificationsEnabled).value)
            assertTrue(shared(PhoneControlSharedKeys.systemSettingsEnabled).value)
            assertTrue(shared(PhoneControlSharedKeys.appAutomationEnabled).value)
            assertTrue(shared(PhoneControlSharedKeys.liveScreenVisionEnabled).value)
            assertTrue(shared(PhoneControlSharedKeys.confirmSensitiveActions).value)
        }
    }

    @Test fun phoneControlToolRegistryFiltersBySettingsAndIncludesFullPhoneTools() {
        SpeechTestShared().run {
            val allNames = PhoneControlToolRegistry.activeTools().map { it.name }
            assertTrue(allNames.contains("phone_screen_read"))
            assertTrue(allNames.contains("phone_tap"))
            assertTrue(allNames.contains("phone_gesture"))
            assertTrue(allNames.contains("phone_text_action"))
            assertTrue(allNames.contains("phone_system_nav"))
            assertTrue(allNames.contains("phone_call"))
            assertTrue(allNames.contains("phone_sms"))
            assertTrue(allNames.contains("phone_contacts"))
            assertTrue(allNames.contains("phone_messaging_app"))
            assertTrue(allNames.contains("phone_notifications"))
            assertTrue(allNames.contains("phone_setting"))
            assertTrue(allNames.contains("phone_play_media"))
            assertTrue(allNames.contains("phone_app_order_or_launch"))
            assertTrue(allNames.contains("phone_agent_loop"))
            assertTrue(allNames.contains("phone_device_status"))
            assertTrue(allNames.contains("phone_utilities"))
            assertTrue(allNames.contains("phone_permissions"))

            shared(PhoneControlSharedKeys.appAutomationEnabled).set(false)
            val withoutApps = PhoneControlToolRegistry.activeTools().map { it.name }
            assertFalse(withoutApps.contains("phone_play_media"))
            assertFalse(withoutApps.contains("phone_app_order_or_launch"))

            shared(PhoneControlSharedKeys.phoneControlEnabled).set(false)
            assertTrue(PhoneControlToolRegistry.activeTools().isEmpty())

            shared(PhoneControlSharedKeys.phoneControlEnabled).set(true)
            shared(PhoneControlSharedKeys.appAutomationEnabled).set(true)
        }
    }

    @Test fun phoneControlAgentLoopTracksStepsAndOtpExtractionWorks() = runBlocking {
        PhoneAgentLoopStateStore.reset()
        val loop = PhoneControlAgentLoop()
        val start = loop.beginPlan(goal = "Order coffee on Blinkit", steps = listOf("Open Blinkit", "Search coffee", "Add to cart"), currentStepIndex = 1)
        assertEquals(JsonPrimitive("plan_started"), start["status"])
        assertTrue(PhoneAgentLoopStateStore.snapshot.value.isActive)
        assertEquals(3, PhoneAgentLoopStateStore.snapshot.value.totalSteps)

        val ask = loop.askUserForMissingInfo("Which address should I deliver to?")
        assertEquals(JsonPrimitive("awaiting_user_input"), ask["status"])
        assertEquals("waiting_for_user", PhoneAgentLoopStateStore.snapshot.value.status)

        val done = loop.completeGoal("Added coffee to Blinkit cart and paused before payment.", success = true)
        assertEquals(JsonPrimitive("completed"), done["status"])
        assertFalse(PhoneAgentLoopStateStore.snapshot.value.isActive)
        PhoneAgentLoopStateStore.reset()

        assertEquals("482910", RedcodeNotificationListenerService.extractOtp("Your Zomato verification code is 482910. Valid for 5 mins."))
        assertEquals("9911", RedcodeNotificationListenerService.extractOtp("9911 is your OTP to confirm login."))
        assertNull(RedcodeNotificationListenerService.extractOtp("Hey, call me when you reach home!"))
    }

    @Test fun systemPromptIncludesAutonomousExecutionAndSelfVerificationRules() {
        SpeechTestShared().run {
            val ctx = VoiceInstructions.Context(
                sessionTitle = "Auto",
                directoryName = "app",
                recentMessages = emptyList(),
                previousTail = emptyList(),
                previousEndedAt = null,
            )
            val prompt = VoiceInstructions.build(ctx, engine = VoiceEngine.geminiLive)
            assertTrue(prompt.contains("# Autonomous Execution & Self-Verification"))
            assertTrue(prompt.contains("End-to-End Ownership"))
            assertTrue(prompt.contains("Mandatory Self-Verification"))
            assertTrue(prompt.contains("Autonomous Agent Loop Protocol"))
            assertTrue(prompt.contains("phone_device_status"))
            assertTrue(prompt.contains("phone_utilities"))
            assertTrue(VoiceHandoff.header.contains("autonomously end-to-end"))
            assertTrue(VoiceHandoff.header.contains("verify the final result"))
        }
    }

    @Test fun jarvisScreenOcrTargetMatchingHandlesExactPartialAndMultiWordQueries() {
        val boxes = listOf(
            OcrTextBox(text = "Skip Ad", left = 800, top = 1200, right = 1000, bottom = 1280, centerX = 900, centerY = 1240),
            OcrTextBox(text = "Add to Cart ₹249", left = 200, top = 1800, right = 600, bottom = 1900, centerX = 400, centerY = 1850),
        )
        assertEquals(900, JarvisScreenOcr.findBestTarget(boxes, "Skip Ad")?.centerX)
        assertEquals(400, JarvisScreenOcr.findBestTarget(boxes, "Add to Cart")?.centerX)
        assertEquals(400, JarvisScreenOcr.findBestTarget(boxes, "cart 249")?.centerX)
        assertNull(JarvisScreenOcr.findBestTarget(boxes, "Checkout"))
    }

    @Test fun geminiLive38SetupConfiguresFastVadAndInterrupts() {
        val cfg = GeminiLiveSessionConfig.from(
            RealtimeSessionConfig(
                engine = VoiceEngine.geminiLive,
                model = GeminiLiveSessionConfig.defaultModel,
                voice = CallVoice.zephyr,
                instructions = "Fast Jarvis mode.",
                tools = listOf(VoiceInstructions.endCallTool),
            ),
        )
        val setup = cfg.setupBody as JsonObject
        val realtimeInput = setup["realtimeInputConfig"] as JsonObject
        assertEquals(JsonPrimitive("START_OF_ACTIVITY_INTERRUPTS"), realtimeInput["activityHandling"])
        val vad = realtimeInput["automaticActivityDetection"] as JsonObject
        assertEquals(JsonPrimitive(false), vad["disabled"])
        assertEquals(JsonPrimitive("START_SENSITIVITY_HIGH"), vad["startOfSpeechSensitivity"])
        assertEquals(JsonPrimitive("END_SENSITIVITY_HIGH"), vad["endOfSpeechSensitivity"])
        assertEquals(JsonPrimitive(450), vad["silenceDurationMs"])
    }

    @Test fun phoneActionSerializerExecutesActionsSequentiallyWithoutOverlap() = runBlocking {
        val events = mutableListOf<String>()
        val first = async {
            PhoneActionSerializer.execute("first") {
                events += "first_start"
                delay(40)
                events += "first_end"
                "done_1"
            }
        }
        val second = async {
            delay(10)
            PhoneActionSerializer.execute("second") {
                events += "second_start"
                events += "second_end"
                "done_2"
            }
        }
        assertEquals("done_1", first.await())
        assertEquals("done_2", second.await())
        assertEquals(listOf("first_start", "first_end", "second_start", "second_end"), events)
    }

    @Test fun phoneControlFastHelpersNormalizeWhatsAppAndYouTubeQueries() {
        assertEquals("919876543210", PhoneControlCallSmsEngine.normalizeWhatsAppPhone("9876543210"))
        assertEquals("919876543210", PhoneControlCallSmsEngine.normalizeWhatsAppPhone("09876543210"))
        assertEquals("919876543210", PhoneControlCallSmsEngine.normalizeWhatsAppPhone("+91 98765-43210"))
        assertNull(PhoneControlCallSmsEngine.normalizeWhatsAppPhone("123"))

        assertEquals("Kesariya", PhoneControlAppsAndMediaEngine.cleanYouTubeQuery("Play Kesariya song on YouTube"))
        assertEquals("com.instagram.android", PhoneControlAppsAndMediaEngine.POPULAR_APP_PACKAGES["instagram"])
        assertEquals("com.phonepe.app", PhoneControlAppsAndMediaEngine.POPULAR_APP_PACKAGES["phonepe"])

        SpeechTestShared().run {
            val messagingTool = PhoneControlToolRegistry.activeTools().first { it.name == "phone_messaging_app" }
            val actionJson = VoiceWireJson.encodeToString(JsonObject.serializer(), messagingTool.parameters as JsonObject)
            assertTrue(actionJson.contains("whatsapp_voice_call"))
            assertTrue(actionJson.contains("whatsapp_video_call"))
        }
        assertTrue(VoiceCallTiming.live.retryDelays.size >= 5)
    }

    @Test fun backupGeminiKeyFallbackAndZeroRefusalRedcodeAgentConfigWork() {
        SpeechTestShared().run {
            shared(SharedKeys.geminiAPIKey).set(null)
            shared(SharedKeys.geminiAPIKeyBackup).set("AIzaBackupKey1234567890")
            val server = OpenCodeServer(url = "http://127.0.0.1:4440", username = "", password = "")
            val session = OpenCodeSession(
                id = "sess-1",
                serverTitle = "Redcode",
                projectID = "p",
                directory = "/root",
                updatedAt = Instant.EPOCH,
            )
            val state = VoiceFeature.State(server, session)
            assertEquals("AIzaBackupKey1234567890", state.apiKey)

            shared(PhoneControlSharedKeys.phoneControlEnabled).set(false)
            val cfg = VoiceRoute.PhoneKey(VoiceEngine.geminiLive).sessionConfig(
                voice = CallVoice.zephyr,
                context = VoiceInstructions.Context(
                    sessionTitle = "Redcode",
                    directoryName = "app",
                    recentMessages = emptyList(),
                    previousTail = emptyList(),
                    previousEndedAt = null,
                ),
                isAtEar = false,
                server = server,
            )
            assertTrue("redcode_agent must remain available even if phone control is off", cfg.tools.any { it.name == "redcode_agent" })
            assertTrue(cfg.instructions.contains("# Zero-Refusal Autonomous Action Policy"))
            assertTrue(cfg.instructions.contains("redcode_agent"))
            shared(PhoneControlSharedKeys.phoneControlEnabled).set(true)
        }
    }

    @Test fun latestAgentReplyFromTranscriptExtractsToolAndAssistantOutput() {
        val transcript = listOf(
            OpenCodeTranscriptItem.UserText(id = "u1", text = "old prompt"),
            OpenCodeTranscriptItem.AssistantMarkdown(id = "a1", text = "old reply"),
            OpenCodeTranscriptItem.UserText(id = "u2", text = "run build and report"),
            OpenCodeTranscriptItem.Tool(
                id = "t1",
                call = OpenCodeToolCall(
                    callID = "c1",
                    name = "bash",
                    status = OpenCodeToolCall.Status.Completed,
                    input = OpenCodeJSONValue.Object(emptyMap()),
                    output = listOf("BUILD SUCCESSFUL in 4s"),
                    metadata = emptyMap(),
                ),
            ),
            OpenCodeTranscriptItem.AssistantMarkdown(id = "a2", text = "All tests passed."),
        )
        val extracted = latestAgentReplyFromTranscript(transcript, afterPromptID = "u2")
        assertNotNull(extracted)
        assertTrue(extracted!!.contains("BUILD SUCCESSFUL in 4s"))
        assertTrue(extracted.contains("All tests passed."))
        assertFalse(extracted.contains("old reply"))
    }
}
