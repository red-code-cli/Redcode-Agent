package ai.opencode.app.update

import ai.opencode.app.AppTestShared
import ai.opencode.app.runtime.LOCAL_SERVER_DEFAULT_PASSWORD
import ai.opencode.app.runtime.LOCAL_SERVER_DISPLAY_NAME
import ai.opencode.app.runtime.LOCAL_SERVER_URL
import ai.opencode.app.runtime.LOCAL_SERVER_USERNAME
import ai.opencode.app.runtime.LocalRuntimeKeys
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerSharedKeys
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class AppUpdateTests {
    @get:Rule
    val isolation = TestIsolationRule()

    private val servers = mutableListOf<HttpServer>()
    private val tempDirs = mutableListOf<File>()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.stop(0) } }
        servers.clear()
        tempDirs.forEach { runCatching { it.deleteRecursively() } }
        tempDirs.clear()
    }

    private fun newTempDir(): File =
        Files.createTempDirectory("redcode-update-test-").toFile().also { tempDirs += it }

    private fun dummyApkBytes(payloadText: String = "redcode-apk-payload"): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        out.write(ByteArray(64) { 0x11 })
        out.write(payloadText.toByteArray())
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun startServer(configure: (HttpServer) -> Unit): HttpServer {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        configure(server)
        server.start()
        servers += server
        return server
    }

    private fun fastHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .build()

    private fun stubContext(): Context =
        java.lang.reflect.Proxy.newProxyInstance(
            Context::class.java.classLoader,
            arrayOf(Context::class.java),
        ) { _, method, _ ->
            throw UnsupportedOperationException("Unexpected Context call in unit test: ${method.name}")
        } as Context

    private suspend fun waitUntil(timeoutMs: Long = 8_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Timed out after ${timeoutMs}ms waiting for condition")
            }
            delay(20L)
        }
    }

    @Test
    fun versionComparisonHandlesSemverAndCiBuilds() {
        val ciRelease = UpdateReleaseMetadata(
            versionName = "0.1.0-newsha1",
            versionCode = 12,
            apkUrl = "https://example.invalid/redcode-android.apk",
            packageName = "ai.redcode.mobilecode.debug",
            isPrerelease = true,
        )
        assertTrue(
            AppVersionComparator.isUpdateAvailable(
                currentPackageName = "ai.redcode.mobilecode.debug",
                currentVersionName = "0.1.0-oldsha",
                currentVersionCode = 11,
                candidate = ciRelease,
            ),
        )
        assertFalse(
            AppVersionComparator.isUpdateAvailable(
                currentPackageName = "ai.redcode.mobilecode.debug",
                currentVersionName = "0.1.0-newsha1",
                currentVersionCode = 12,
                candidate = ciRelease,
            ),
        )
        assertFalse(
            "Downgrade must never be offered",
            AppVersionComparator.isUpdateAvailable(
                currentPackageName = "ai.redcode.mobilecode.debug",
                currentVersionName = "0.2.0",
                currentVersionCode = 5,
                candidate = ciRelease,
            ),
        )
        assertFalse(
            "Mismatched package ID must be ignored",
            AppVersionComparator.isUpdateAvailable(
                currentPackageName = "ai.redcode.mobilecode",
                currentVersionName = "0.1.0",
                currentVersionCode = 1,
                candidate = ciRelease,
            ),
        )
        assertFalse(
            "Same versionCode must never loop even if label differs",
            AppVersionComparator.isUpdateAvailable(
                currentPackageName = "ai.redcode.mobilecode",
                currentVersionName = "0.2.0-81ea89e",
                currentVersionCode = 32,
                candidate = UpdateReleaseMetadata(
                    versionName = "0.2.0",
                    versionCode = 32,
                    apkUrl = "https://example.invalid/redcode-release.apk",
                ),
            ),
        )
        assertFalse(
            "Unparseable release title without versionCode must never trigger infinite loop",
            AppVersionComparator.isUpdateAvailable(
                currentPackageName = "ai.redcode.mobilecode",
                currentVersionName = "0.2.0-81ea89e",
                currentVersionCode = 32,
                candidate = UpdateReleaseMetadata(
                    versionName = "Redcode 0.2.0 (81ea89e)",
                    versionCode = 0,
                    apkUrl = "https://example.invalid/redcode-release.apk",
                ),
            ),
        )
        assertTrue(
            "Tag-only higher SemVer release triggers update",
            AppVersionComparator.isUpdateAvailable(
                currentPackageName = "ai.redcode.mobilecode.debug",
                currentVersionName = "0.1.0-newsha1",
                currentVersionCode = 12,
                candidate = UpdateReleaseMetadata(
                    versionName = "0.2.0",
                    versionCode = 0,
                    apkUrl = "https://example.invalid/redcode.apk",
                ),
            ),
        )
    }

    @Test
    fun launchCheckDetectsNewReleaseAndLaterRemindsOnNextLaunch() = runBlocking {
        val tempDir = newTempDir()
        val shared = AppTestShared()
        val apkBytes = dummyApkBytes("release-0.2.0")
        val apkSha = sha256Hex(apkBytes)

        val server = startServer { srv ->
            srv.createContext("/releases") { ex ->
                val baseUrl = "http://127.0.0.1:${srv.address.port}"
                val manifestJson = """
                    {
                      "versionName": "0.2.0",
                      "versionCode": 25,
                      "tagName": "v0.2.0",
                      "releaseNotes": "• Added automatic updater\n• Stability improvements",
                      "apkUrl": "$baseUrl/redcode-android.apk",
                      "assetSizeBytes": ${apkBytes.size},
                      "sha256": "$apkSha",
                      "signingCertSha256": "aaaabbbbccccddddeeeeffff0000111122223333444455556666777788889999",
                      "mandatory": false,
                      "packageName": "ai.redcode.mobilecode.debug"
                    }
                """.trimIndent()
                val releaseListJson = """
                    [
                      {
                        "tag_name": "v0.2.0",
                        "name": "v0.2.0",
                        "body": "Release 0.2.0",
                        "draft": false,
                        "prerelease": false,
                        "published_at": "2026-11-30T19:00:00Z",
                        "assets": [
                          {
                            "name": "redcode-update.json",
                            "browser_download_url": "$baseUrl/redcode-update.json",
                            "size": ${manifestJson.toByteArray().size}
                          }
                        ]
                      }
                    ]
                """.trimIndent()
                val bytes = releaseListJson.toByteArray()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            srv.createContext("/redcode-update.json") { ex ->
                val baseUrl = "http://127.0.0.1:${srv.address.port}"
                val manifestJson = """
                    {
                      "versionName": "0.2.0",
                      "versionCode": 25,
                      "tagName": "v0.2.0",
                      "releaseNotes": "• Added automatic updater\n• Stability improvements",
                      "apkUrl": "$baseUrl/redcode-android.apk",
                      "assetSizeBytes": ${apkBytes.size},
                      "sha256": "$apkSha",
                      "signingCertSha256": "aaaabbbbccccddddeeeeffff0000111122223333444455556666777788889999",
                      "mandatory": false,
                      "packageName": "ai.redcode.mobilecode.debug"
                    }
                """.trimIndent().toByteArray()
                ex.sendResponseHeaders(200, manifestJson.size.toLong())
                ex.responseBody.use { it.write(manifestJson) }
            }
        }

        val installedV1 = AppVersionInfo(
            packageName = "ai.redcode.mobilecode.debug",
            versionName = "0.1.0-65f2bee",
            versionCode = 11L,
            signingCertSha256 = setOf("aaaabbbbccccddddeeeeffff0000111122223333444455556666777788889999"),
        )

        val checker = UpdateVersionChecker(
            httpClient = fastHttpClient(),
            releasesApiUrl = "http://127.0.0.1:${server.address.port}/releases",
            allowInsecureHttpForTests = true,
        )

        fun buildManager(installed: AppVersionInfo): LiveUpdateManager = LiveUpdateManager(
            contextProvider = { stubContext() },
            storeProvider = { shared.store },
            checker = checker,
            updatesDirProvider = { File(tempDir, "redcode-updates") },
            verifierOverride = UpdateVerifier(contextProvider = { stubContext() }) { null },
            installerOverride = UpdateInstaller(FakeInstallPlatform()),
            installedInfoProvider = { installed },
            connectivityMonitorEnabled = false,
        )

        val firstLaunchManager = buildManager(installedV1)
        firstLaunchManager.checkOnAppLaunch()

        waitUntil { firstLaunchManager.state.value.isDialogVisible }
        assertEquals("0.2.0", firstLaunchManager.state.value.availableRelease?.versionName)
        assertEquals(UpdatePhase.Available, firstLaunchManager.state.value.phase)
        assertFalse(firstLaunchManager.state.value.isMandatory)

        // Tap Later: hides dialog for this session while keeping pending update persisted.
        firstLaunchManager.dismissForLater()
        assertFalse(firstLaunchManager.state.value.isDialogVisible)
        assertTrue(shared.store.reference(UpdateKeys.pendingReleaseJson).value.contains("0.2.0"))

        // Subsequent launch in a fresh manager instance still reminds immediately.
        val secondLaunchManager = buildManager(installedV1)
        secondLaunchManager.checkOnAppLaunch()
        assertTrue(secondLaunchManager.state.value.isDialogVisible)
        assertEquals("0.2.0", secondLaunchManager.state.value.availableRelease?.versionName)
    }

    @Test
    fun mandatoryUpdateCannotBeDismissedByLater() = runTest {
        val tempDir = newTempDir()
        val shared = AppTestShared()
        val release = UpdateReleaseMetadata(
            versionName = "0.3.0",
            versionCode = 30,
            releaseNotes = "Critical security update",
            apkUrl = "https://example.invalid/update.apk",
            mandatory = true,
            packageName = "ai.redcode.mobilecode.debug",
        )
        shared.store.reference(UpdateKeys.pendingReleaseJson).set(
            kotlinx.serialization.json.Json.encodeToString(UpdateReleaseMetadata.serializer(), release),
        )

        val offlineServer = startServer { srv ->
            srv.createContext("/releases") { ex ->
                val body = "offline".toByteArray()
                ex.sendResponseHeaders(503, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        val manager = LiveUpdateManager(
            contextProvider = { stubContext() },
            storeProvider = { shared.store },
            checker = UpdateVersionChecker(
                httpClient = fastHttpClient(),
                releasesApiUrl = "http://127.0.0.1:${offlineServer.address.port}/releases",
                allowInsecureHttpForTests = true,
            ),
            updatesDirProvider = { File(tempDir, "redcode-updates") },
            verifierOverride = UpdateVerifier(contextProvider = { stubContext() }) { null },
            installerOverride = UpdateInstaller(FakeInstallPlatform()),
            installedInfoProvider = {
                AppVersionInfo("ai.redcode.mobilecode.debug", "0.1.0", 10L)
            },
            connectivityMonitorEnabled = false,
        )

        manager.checkOnAppLaunch()
        assertTrue(manager.state.value.isDialogVisible)
        assertTrue(manager.state.value.isMandatory)

        manager.dismissForLater()
        assertTrue("Mandatory update must stay visible", manager.state.value.isDialogVisible)
    }

    @Test
    fun downloaderResumesPartialTransferAndVerifiesSignatureAndInstallsAndPreservesRuntimeData() = runBlocking {
        val baseDir = newTempDir()
        val shared = AppTestShared()

        // Populate existing Ubuntu runtime, "Redcode" password, port 4440 server, and session history.
        val ubuntuPasswd = File(baseDir, "ubuntu-rootfs/etc/passwd").apply {
            parentFile?.mkdirs()
            writeText("root:x:0:0:root:/root:/bin/bash\n")
        }
        val runtimeInstallState = File(baseDir, "redcode-runtime/install-state.json").apply {
            parentFile?.mkdirs()
            writeText("""{"completedSteps":["PrepareRuntime","StartServer"]}""")
        }
        val localServer = OpenCodeServer(
            url = LOCAL_SERVER_URL,
            username = LOCAL_SERVER_USERNAME,
            password = LOCAL_SERVER_DEFAULT_PASSWORD,
            name = LOCAL_SERVER_DISPLAY_NAME,
        )
        shared.run {
            shared.store.reference(LocalRuntimeKeys.serverPassword).set("Redcode")
            shared.store.reference(LocalRuntimeKeys.setupComplete).set(true)
            shared.store.reference(ServerSharedKeys.savedServer).set(localServer)
            shared.store.reference(SharedKeys.lastViewedSessionIDs).set(mapOf(localServer.persistenceID to "ses_keep_1"))
        }

        val fullApk = dummyApkBytes("signed-release-0.2.0-" + "x".repeat(4096))
        val fullSha = sha256Hex(fullApk)
        val certSha = "11223344556677889900aabbccddeeff11223344556677889900aabbccddeeff"
        val partialPrefixLen = 512
        var sawRangeHeader: String? = null

        val server = startServer { srv ->
            srv.createContext("/apk") { ex ->
                val rangeHeader = ex.requestHeaders.getFirst("Range")
                sawRangeHeader = rangeHeader
                val start = rangeHeader
                    ?.removePrefix("bytes=")
                    ?.substringBefore("-")
                    ?.toIntOrNull() ?: 0
                if (start > 0 && start < fullApk.size) {
                    val slice = fullApk.copyOfRange(start, fullApk.size)
                    ex.responseHeaders.add("Content-Range", "bytes $start-${fullApk.size - 1}/${fullApk.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                    ex.responseBody.use { it.write(slice) }
                } else {
                    ex.sendResponseHeaders(200, fullApk.size.toLong())
                    ex.responseBody.use { it.write(fullApk) }
                }
            }
            srv.createContext("/releases") { ex ->
                val apkUrl = "http://127.0.0.1:${srv.address.port}/apk"
                val json = """
                    [
                      {
                        "tag_name": "v0.2.0",
                        "name": "v0.2.0",
                        "body": "version 0.2.0, code 25\nSHA256: $fullSha\nSigning-Cert-SHA256: $certSha",
                        "draft": false,
                        "prerelease": false,
                        "assets": [
                          {
                            "name": "redcode-android.apk",
                            "browser_download_url": "$apkUrl",
                            "size": ${fullApk.size}
                          }
                        ]
                      }
                    ]
                """.trimIndent().toByteArray()
                ex.sendResponseHeaders(200, json.size.toLong())
                ex.responseBody.use { it.write(json) }
            }
        }

        val updatesDir = File(baseDir, "redcode-updates").apply { mkdirs() }
        val releaseMeta = UpdateReleaseMetadata(
            versionName = "0.2.0",
            versionCode = 25L,
            tagName = "v0.2.0",
            releaseNotes = "Update notes",
            apkUrl = "http://127.0.0.1:${server.address.port}/apk",
            assetSizeBytes = fullApk.size.toLong(),
            sha256 = fullSha,
            signingCertSha256 = certSha,
            packageName = "ai.redcode.mobilecode.debug",
        )
        // Seed interrupted partial download to prove HTTP Range resume works cleanly.
        File(updatesDir, "redcode-${releaseMeta.cacheKey}.apk.part").writeBytes(fullApk.copyOfRange(0, partialPrefixLen))

        val installedV1 = AppVersionInfo(
            packageName = "ai.redcode.mobilecode.debug",
            versionName = "0.1.0-65f2bee",
            versionCode = 11L,
            signingCertSha256 = setOf(certSha),
        )
        val fakeInstallPlatform = FakeInstallPlatform(canInstall = false)
        val downloader = UpdateDownloader(
            updatesDirProvider = { updatesDir },
            httpClient = fastHttpClient(),
            allowInsecureHttpForTests = true,
        )
        val verifier = UpdateVerifier(
            contextProvider = { stubContext() },
            inspector = {
                ApkArchiveMetadata(
                    packageName = "ai.redcode.mobilecode.debug",
                    versionName = "0.2.0",
                    versionCode = 25L,
                    signingCertSha256 = setOf(certSha),
                )
            },
        )
        val manager = LiveUpdateManager(
            contextProvider = { stubContext() },
            storeProvider = { shared.store },
            checker = UpdateVersionChecker(
                httpClient = fastHttpClient(),
                releasesApiUrl = "http://127.0.0.1:${server.address.port}/releases",
                allowInsecureHttpForTests = true,
            ),
            updatesDirProvider = { updatesDir },
            downloaderOverride = downloader,
            verifierOverride = verifier,
            installerOverride = UpdateInstaller(fakeInstallPlatform),
            installedInfoProvider = { installedV1 },
            connectivityMonitorEnabled = false,
        )

        manager.checkOnAppLaunch()
        waitUntil { manager.state.value.availableRelease != null }

        manager.startUpdate()
        // Without Unknown App Sources permission, transitions cleanly to PermissionRequired after verifying APK.
        waitUntil { manager.state.value.phase == UpdatePhase.PermissionRequired }
        assertEquals("bytes=$partialPrefixLen-", sawRangeHeader)
        assertNotNull(manager.state.value.downloadedApkPath)
        assertEquals(fullApk.size.toLong(), manager.state.value.downloadedBytes)

        // User grants permission and returns to app -> resumes install automatically.
        manager.requestInstallPermissionSettings()
        assertEquals(1, fakeInstallPlatform.settingsOpens)
        fakeInstallPlatform.canInstall = true
        manager.onHostResumed(canInstallPackages = true)

        waitUntil { fakeInstallPlatform.installCalls == 1 }
        assertEquals(UpdatePhase.Installing, manager.state.value.phase)

        // Simulate installer success + relaunch under new version 0.2.0 (25).
        manager.handleInstallStatus(PackageInstaller.STATUS_SUCCESS, null, null)
        assertFalse(manager.state.value.isDialogVisible)

        val postUpdateServer = startServer { srv ->
            srv.createContext("/releases") { ex ->
                val empty = "[]".toByteArray()
                ex.sendResponseHeaders(200, empty.size.toLong())
                ex.responseBody.use { it.write(empty) }
            }
        }
        val postUpdateManager = LiveUpdateManager(
            contextProvider = { stubContext() },
            storeProvider = { shared.store },
            checker = UpdateVersionChecker(
                httpClient = fastHttpClient(),
                releasesApiUrl = "http://127.0.0.1:${postUpdateServer.address.port}/releases",
                allowInsecureHttpForTests = true,
            ),
            updatesDirProvider = { updatesDir },
            downloaderOverride = downloader,
            verifierOverride = verifier,
            installerOverride = UpdateInstaller(fakeInstallPlatform),
            installedInfoProvider = { installedV1.copy(versionName = "0.2.0", versionCode = 25L) },
            connectivityMonitorEnabled = false,
        )
        postUpdateManager.checkOnAppLaunch()
        waitUntil { postUpdateManager.state.value.phase == UpdatePhase.Idle }
        assertEquals("0.2.0", postUpdateManager.state.value.currentVersionName)
        assertFalse(postUpdateManager.state.value.isDialogVisible)

        // Ubuntu runtime, "Redcode" password, setup marker, saved server port 4440, and session history remain untouched!
        assertTrue(ubuntuPasswd.exists())
        assertTrue(runtimeInstallState.exists())
        assertEquals("Redcode", shared.store.reference(LocalRuntimeKeys.serverPassword).value)
        assertTrue(shared.store.reference(LocalRuntimeKeys.setupComplete).value)
        assertEquals(LOCAL_SERVER_URL, shared.store.reference(ServerSharedKeys.savedServer).value?.url)
        assertEquals("ses_keep_1", shared.store.reference(SharedKeys.lastViewedSessionIDs).value[localServer.persistenceID])
    }

    @Test
    fun verifierRejectsBadChecksumBadCertAndMismatchedPackageAndDeletesApk() = runTest {
        val dir = newTempDir()
        val validApkBytes = dummyApkBytes("legit-apk")
        val validSha = sha256Hex(validApkBytes)
        val certGood = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val certEvil = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val installed = AppVersionInfo("ai.redcode.mobilecode.debug", "0.1.0", 10L, setOf(certGood))
        val release = UpdateReleaseMetadata(
            versionName = "0.2.0",
            versionCode = 20L,
            apkUrl = "https://example.invalid/update.apk",
            sha256 = validSha,
            signingCertSha256 = certGood,
        )

        // 1. Wrong checksum -> rejected + file deleted.
        val badChecksumFile = File(dir, "bad-sha.apk").apply { writeBytes(dummyApkBytes("tampered")) }
        val verifierOkInspector = UpdateVerifier({ stubContext() }) {
            ApkArchiveMetadata("ai.redcode.mobilecode.debug", "0.2.0", 20L, setOf(certGood))
        }
        val shaFail = verifierOkInspector.verify(badChecksumFile, release, installed)
        assertTrue(shaFail.isFailure)
        assertFalse(badChecksumFile.exists())

        // 2. Incompatible signing certificate -> rejected + file deleted.
        val wrongCertFile = File(dir, "bad-cert.apk").apply { writeBytes(validApkBytes) }
        val wrongCertVerifier = UpdateVerifier({ stubContext() }) {
            ApkArchiveMetadata("ai.redcode.mobilecode.debug", "0.2.0", 20L, setOf(certEvil))
        }
        val certFail = wrongCertVerifier.verify(wrongCertFile, release, installed)
        assertTrue(certFail.isFailure)
        assertTrue(certFail.exceptionOrNull()?.message.orEmpty().contains("certificate", ignoreCase = true))
        assertFalse(wrongCertFile.exists())

        // 3. Wrong application ID -> rejected + file deleted.
        val wrongPkgFile = File(dir, "bad-pkg.apk").apply { writeBytes(validApkBytes) }
        val wrongPkgVerifier = UpdateVerifier({ stubContext() }) {
            ApkArchiveMetadata("com.other.app", "0.2.0", 20L, setOf(certGood))
        }
        val pkgFail = wrongPkgVerifier.verify(wrongPkgFile, release, installed)
        assertTrue(pkgFail.isFailure)
        assertFalse(wrongPkgFile.exists())

        // 4. Corrupt non-ZIP archive -> rejected + file deleted.
        val corruptBytes = "not-a-zip-archive-at-all-not-a-zip-archive-at-all-0123456789abcdef".toByteArray()
        val corruptFile = File(dir, "corrupt.apk").apply { writeBytes(corruptBytes) }
        val corruptFail = verifierOkInspector.verify(
            corruptFile,
            release.copy(sha256 = sha256Hex(corruptBytes)),
            installed,
        )
        assertTrue(corruptFail.isFailure)
        assertFalse(corruptFile.exists())

        // 5. Malformed non-hex release signingCertSha256 still passes when installed cert & checksum match.
        val validFileWithMalformedMeta = File(dir, "ok-fallback.apk").apply { writeBytes(validApkBytes) }
        val nonHexOutcome = verifierOkInspector.verify(
            validFileWithMalformedMeta,
            release.copy(signingCertSha256 = "certificate sha-256 digest"),
            installed,
        )
        assertTrue(nonHexOutcome.isSuccess)
    }

    @Test
    fun networkFailureDoesNotCrashAndEnforcesHttpsInProduction() = runTest {
        val dir = newTempDir()
        val shared = AppTestShared()

        val failingServer = startServer { srv ->
            srv.createContext("/releases") { ex ->
                val msg = "Internal Server Error".toByteArray()
                ex.sendResponseHeaders(500, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
            }
        }

        val manager = LiveUpdateManager(
            contextProvider = { stubContext() },
            storeProvider = { shared.store },
            checker = UpdateVersionChecker(
                httpClient = fastHttpClient(),
                releasesApiUrl = "http://127.0.0.1:${failingServer.address.port}/releases",
                allowInsecureHttpForTests = true,
            ),
            updatesDirProvider = { File(dir, "redcode-updates") },
            verifierOverride = UpdateVerifier({ stubContext() }) { null },
            installerOverride = UpdateInstaller(FakeInstallPlatform()),
            installedInfoProvider = { AppVersionInfo("ai.redcode.mobilecode.debug", "0.1.0", 10L) },
            connectivityMonitorEnabled = false,
        )

        val checkOutcome = manager.checkForUpdates(force = true)
        assertTrue(checkOutcome.isFailure)
        assertFalse(manager.state.value.isDialogVisible)
        assertNull(manager.state.value.availableRelease)

        // Production checker / downloader rejects plain HTTP URLs.
        val strictChecker = UpdateVersionChecker(httpClient = fastHttpClient(), allowInsecureHttpForTests = false)
        assertFalse(strictChecker.isSafeDownloadUrl("http://example.com/app.apk"))
        assertTrue(strictChecker.isSafeDownloadUrl("https://github.com/red-code-cli/Redcode-Agent/releases/download/dev-latest/redcode-android.apk"))

        val strictDownloader = UpdateDownloader(updatesDirProvider = { File(dir, "redcode-updates") }, httpClient = fastHttpClient())
        val downloadOutcome = strictDownloader.download(
            UpdateReleaseMetadata(versionName = "0.2.0", apkUrl = "http://insecure.example/app.apk"),
        ) {}
        assertTrue(downloadOutcome.isFailure)
    }

    private class FakeInstallPlatform(
        var canInstall: Boolean = true,
        var fallbackSuccess: Boolean = false,
    ) : UpdateInstallPlatform {
        var settingsOpens = 0
        var installCalls = 0
        var fallbackCalls = 0
        var lastInstalledFile: File? = null

        override fun canRequestPackageInstalls(): Boolean = canInstall

        override fun openInstallPermissionSettings(): Boolean {
            settingsOpens++
            return true
        }

        override suspend fun installApk(apkFile: File, release: UpdateReleaseMetadata): Result<Unit> {
            installCalls++
            lastInstalledFile = apkFile
            return Result.success(Unit)
        }

        override fun launchUserConfirmation(confirmIntent: Intent) {}

        override fun openApkInSystemInstaller(apkFile: File): Boolean {
            fallbackCalls++
            return fallbackSuccess
        }
    }
}
