package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start

/** The Workspace page with an integrator's folder, and the description of the delivery that needs no session. */
class HostedWorkspacePageIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `serve the page with the integrator's folder and describe the delivery without a session`() {
        val archive = archive()
        val archiveSha256 = digest(Files.readAllBytes(archive))
        val assets = Files.createDirectory(root.resolve("assets"))
        val ontology = Files.writeString(assets.resolve("core.ttl"), "@prefix arch: <https://example.org/arch#> .")
        val assetSha256 = digest("core.ttl\t${digest(Files.readAllBytes(ontology))}\n".toByteArray())
        val folder = Files.createDirectory(root.resolve("extension"))
        Files.writeString(folder.resolve("extension.css"), "la-workspace { --law-accent: #0a7c6e; }")
        Files.writeString(folder.resolve("extension.js"), "export function configure(config) { return config; }")
        Files.writeString(Files.createDirectory(folder.resolve("images")).resolve("mark.svg"), "<svg xmlns=\"http://www.w3.org/2000/svg\"/>")
        Files.writeString(folder.resolve(".hidden.css"), "hidden")
        Files.writeString(folder.resolve("tool.exe"), "binary")
        Files.createSymbolicLink(folder.resolve("outside.css"), Files.writeString(root.resolve("outside.css"), "outside"))

        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer,
                    "--linked-archi.workspace-delivery.archive=$archive",
                    "--linked-archi.workspace-delivery.sha256=$archiveSha256",
                    "--linked-archi.workspace-delivery.metamodel-assets=$assets",
                    "--linked-archi.workspace-delivery.metamodel-sha256=$assetSha256",
                    "--linked-archi.workspace-delivery.tenant-id=$TENANT",
                    "--linked-archi.workspace-delivery.model-id=$MODEL",
                    "--linked-archi.workspace-delivery.extension-directory=$folder",
                    sources = arrayOf(HeldRequests::class.java),
                ).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    browser(app).use { anonymous ->
                        val delivery = anonymous.expectResponse(200, "/workspace/delivery.json")
                        assertTrue(delivery.headers().firstValue("Cache-Control").orElse("").contains("no-cache"))
                        val described = anonymous.expect(200, "/workspace/delivery.json")
                        assertEquals(setOf("version", "build", "metamodel", "earlierMetamodels"), described.propertyNames().toSet())
                        assertEquals("0.2.0-test", described.required("version").asString())
                        assertEquals("/workspace/build/$archiveSha256/", described.required("build").asString())
                        assertEquals("/workspace/metamodel/$assetSha256/", described.required("metamodel").asString())
                        assertEquals(0, described.required("earlierMetamodels").size())
                        // What it names is answered without a session too; the page and what only it loads are not.
                        anonymous.expectResponse(200, "/workspace/build/$archiveSha256/la-workspace.js")
                        val licences = anonymous.expectResponse(200, "/workspace/build/$archiveSha256/third-party-licences.txt")
                        assertEquals("text/plain;charset=UTF-8", licences.headers().firstValue("Content-Type").orElse("").replace(" ", ""))
                        assertEquals(LICENCES, licences.body().decodeToString())
                        for (path in listOf("/workspace/", "/workspace/page.css", "/workspace/launch.js",
                                "/workspace/extension/extension.css", "/workspace/extension/extension.js")) {
                            anonymous.expectResponse(401, path)
                        }
                    }
                    browser(app).use { member ->
                        val csrf = member.login(issuer, "viewer")
                        val page = page(member)
                        assertTrue(page.contains("<link rel=\"stylesheet\" href=\"/workspace/page.css\">"), page)
                        assertTrue(page.contains("<link rel=\"stylesheet\" href=\"/workspace/extension/extension.css\">"), page)
                        assertTrue(page.contains("data-extension=\"/workspace/extension/extension.js\""), page)
                        assertTrue(page.contains("<div id=\"workspace-host\""), page)
                        assertFalse(page.contains("<main"), "The Workspace has a main region of its own")

                        val styles = member.expectResponse(200, "/workspace/page.css")
                        assertEquals("text/css;charset=UTF-8", styles.headers().firstValue("Content-Type").orElse("").replace(" ", ""))
                        val module = member.expectResponse(200, "/workspace/extension/extension.js")
                        assertTrue(module.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"))
                        assertEquals("no-cache", module.headers().firstValue("Cache-Control").orElse(""))
                        assertTrue(module.headers().firstValue("Content-Security-Policy").orElse("").contains("script-src 'self'"))
                        assertEquals("export function configure(config) { return config; }", module.body().decodeToString())
                        val mark = member.expectResponse(200, "/workspace/extension/images/mark.svg")
                        assertTrue(mark.headers().firstValue("Content-Type").orElse("").startsWith("image/svg+xml"))
                        // A hidden file, a type the page does not load, a link out of the folder, a folder, a missing file.
                        for (path in listOf(".hidden.css", "tool.exe", "outside.css", "images", "missing.css")) {
                            member.expectResponse(404, "/workspace/extension/$path")
                        }

                        // The folder is read at each request: a change shows on the next reload.
                        Files.delete(folder.resolve("extension.js"))
                        Files.writeString(folder.resolve("extension.css"), "la-workspace { --law-accent: #123456; }")
                        val changed = page(member)
                        assertFalse(changed.contains("data-extension"), changed)
                        assertTrue(changed.contains("/workspace/extension/extension.css"), changed)
                        assertEquals("la-workspace { --law-accent: #123456; }",
                            member.expectResponse(200, "/workspace/extension/extension.css").body().decodeToString())
                        member.expectResponse(404, "/workspace/extension/extension.js")
                        Files.delete(folder.resolve("extension.css"))
                        assertFalse(page(member).contains("/workspace/extension/"))

                        // The member signs out while a request for the page is under way. The security filters have
                        // let that request in, and it has no account any more when the page's route runs (TEN-02).
                        val late = CompletableFuture.supplyAsync {
                            member.status("/workspace/", headers = mapOf("Accept" to "text/html", HeldRequests.HEADER to "held"))
                        }
                        val requests = app.getBean(HeldRequests::class.java)
                        requests.whileHeld { member.signOut(csrf) }
                        assertEquals(401, late.get(HeldRequests.WAIT_SECONDS, TimeUnit.SECONDS), "The page request under way at sign-out")
                        assertEquals(emptyList<String>(), requests.failures.map(Exception::toString), "The page's route failed")
                    }
                }
            }
        }
    }

    private fun page(member: HostedTestBrowser): String =
        member.expectResponse(200, "/workspace/", headers = mapOf("Accept" to "text/html")).body().decodeToString()

    private fun seed(db: Connection, issuer: String) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Example")
        mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, WORKSPACE, "Architecture")
        mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, "viewer")
        mutate(db, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
            TENANT, WORKSPACE, issuer, "viewer", "viewer")
        mutate(db, "INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend) VALUES (?, ?, ?, ?, ?)",
            TENANT, MODEL, WORKSPACE, "https://example.org/acme/shop/model", "git")
        db.commit()
    }

    private fun archive(): Path {
        val archive = root.resolve("workspace.tgz")
        val entries = mapOf(
            "package/package.json" to """{"name":"@linked.archi/workspace","version":"0.2.0-test"}""",
            "package/dist/la-workspace.js" to "export {}",
            "package/dist/third-party-licences.txt" to LICENCES,
            "package/dist/la-gram-session/index.html" to "<!doctype html>",
            "package/dist/metamodel-studio/index.html" to "<!doctype html>",
        )
        TarArchiveOutputStream(GZIPOutputStream(Files.newOutputStream(archive))).use { tar ->
            for ((name, text) in entries) {
                val bytes = text.toByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        return archive
    }

    private fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private companion object {
        const val TENANT = "example"
        const val WORKSPACE = "architecture"
        const val MODEL = "shop"
        const val LICENCES = "Copyright © 2026 Zoë Example"
    }
}
