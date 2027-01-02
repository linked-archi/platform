package org.linkedarchi.platform.hosted

import java.security.MessageDigest
import java.text.Normalizer
import java.util.HexFormat
import org.linkedarchi.platform.Json
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

internal class AccountFailure(val status: Int, val code: String, message: String) : RuntimeException(message)

/**
 * Returns [text] as the name of a person that other members can see, or `null` if it cannot be one (PD-31).
 *
 * A name has 1 to 80 characters on one line, among them a letter or a digit. A text with `@` is refused, because some
 * identity providers give the e-mail address as the name, and members must not see each other's address. Characters
 * that change the direction of the text are refused too, because they can make a name look like another one.
 */
internal fun personName(text: String?): String? {
    if (text == null || !wellFormed(text)) return null
    val name = Normalizer.normalize(text, Normalizer.Form.NFC).replace(whitespace, " ").trim()
    val characters = name.codePoints().toArray()
    return name.takeIf {
        characters.size in 1..MAX_PERSON_NAME && characters.any(Character::isLetterOrDigit) &&
            characters.none { it in directionMarks || Character.isISOControl(it) } &&
            // The compatibility form also finds the wide and the small form of the sign.
            '@' !in Normalizer.normalize(name, Normalizer.Form.NFKC)
    }
}

/** The name that the identity provider gave for the account, if members can see it as a name. */
internal fun OidcUser.providerName(): String? = personName(fullName)

private const val MAX_PERSON_NAME = 80
private val whitespace = Regex("[\\s\\p{Z}]+")
private val directionMarks = setOf(0x061C, 0x200E, 0x200F) + (0x202A..0x202E) + (0x2066..0x2069)

/** What an account set for itself. A setting that is `null` is as the installation or the browser has it. */
data class AccountSettings(
    /** The model that `/workspace/` opens when its address names none. */
    val firstModel: String? = null,
    /** The language tag, such as `en-GB`, whose way of writing dates and numbers the Workspace uses. */
    val formats: String? = null,
)

data class Account(val chosenName: String?, val providerName: String?, val settings: AccountSettings) {
    /** The name that the other members see, or `null` if the account has none. */
    val name: String? get() = chosenName ?: providerName

    /**
     * Changes with everything that the account changes itself. The provider's name is left out, so a sign-in on another
     * page that brings a new one does not refuse a change that is under way.
     */
    val revision: String by lazy {
        val own = listOf(chosenName, settings.firstModel, settings.formats)
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Json.encode(own).toByteArray(Charsets.UTF_8)))
    }
}

/**
 * The changes to an account, by the name of the field. A value of `null` takes the name or the setting away. A field
 * that is not in a map stays as it is.
 */
internal data class AccountChange(val names: Map<String, String?>, val settings: Map<String, String?>)

/**
 * The names of the signed-in accounts, and what each account set for itself (PD-31). The platform keeps both for members
 * only. A name is the account's in the whole installation, because it stands beside the account's changes. Settings
 * belong to a tenant, because the model that opens first does.
 */
@Service
class Accounts(private val jdbc: JdbcClient, private val models: HostedModelRegistry) {
    fun find(tenantId: String, principal: HostedPrincipal): Account {
        requireMember(tenantId, principal, lock = false)
        return read(tenantId, principal)
    }

    @Transactional
    internal fun update(tenantId: String, principal: HostedPrincipal, revision: String, change: AccountChange): Account {
        // The membership is locked before the account, in the order in which the removal of a member changes them. So no
        // settings are written for an account that is being removed.
        requireMember(tenantId, principal, lock = true)
        jdbc.sql("SELECT subject FROM principals WHERE issuer = :issuer AND subject = :subject FOR UPDATE")
            .account(principal).query(String::class.java).single()
        if (read(tenantId, principal).revision != revision)
            throw AccountFailure(412, "account_changed", "Your settings were changed on another page. Reload them and try again.")
        change.settings[FIRST_MODEL]?.let {
            if (models.find(tenantId, it, principal) == null)
                throw AccountFailure(400, "invalid_request", "Choose a model that you can open.")
        }
        if (CHOSEN_NAME in change.names) jdbc.sql("""
            UPDATE principals SET chosen_name = :name, actor_id = :actorId WHERE issuer = :issuer AND subject = :subject
        """.trimIndent()).account(principal).param("name", change.names[CHOSEN_NAME])
            .param("actorId", principal.editingActorId()).update()
        // A setting that a later version of the platform wrote stays there when an operator goes back to this version.
        if (change.settings.isNotEmpty()) jdbc.sql("""
            INSERT INTO account_settings AS kept (tenant_id, issuer, subject, settings)
            VALUES (:tenantId, :issuer, :subject, jsonb_strip_nulls(CAST(:settings AS jsonb)))
            ON CONFLICT (tenant_id, issuer, subject) DO UPDATE
               SET settings = jsonb_strip_nulls(kept.settings || CAST(:settings AS jsonb)), changed_at = CURRENT_TIMESTAMP
        """.trimIndent()).account(principal).param("tenantId", tenantId).param("settings", Json.encode(change.settings)).update()
        return read(tenantId, principal)
    }

    /** Returns the name that the other members see for this account, or `null` if the platform keeps none. */
    fun name(principal: HostedPrincipal): String? =
        jdbc.sql("SELECT COALESCE(chosen_name, provider_name) FROM principals WHERE issuer = :issuer AND subject = :subject")
            .account(principal).query<String?> { row, _ -> row.getString(1) }.list().firstOrNull()

    /** Returns the name of the person whose changes carry this author id. It is there for a removed member too. */
    fun nameOfAuthor(actorId: String): String? =
        jdbc.sql("SELECT COALESCE(chosen_name, provider_name) FROM principals WHERE actor_id = :actorId")
            .param("actorId", actorId).query<String?> { row, _ -> row.getString(1) }.list().firstOrNull()

    /** Returns the model that the account chose to open first. The account may have lost its access to it since. */
    fun firstModel(tenantId: String, principal: HostedPrincipal): String? = settings(tenantId, principal).firstModel

    private fun read(tenantId: String, principal: HostedPrincipal): Account {
        val settings = settings(tenantId, principal)
        return jdbc.sql("SELECT chosen_name, provider_name FROM principals WHERE issuer = :issuer AND subject = :subject")
            .account(principal).query { row, _ -> Account(row.getString(1), row.getString(2), settings) }.single()
    }

    private fun settings(tenantId: String, principal: HostedPrincipal): AccountSettings = jdbc.sql("""
        SELECT settings ->> '$FIRST_MODEL', settings ->> '$FORMATS' FROM account_settings
         WHERE tenant_id = :tenantId AND issuer = :issuer AND subject = :subject
    """.trimIndent()).account(principal).param("tenantId", tenantId)
        .query { row, _ -> AccountSettings(row.getString(1), row.getString(2)) }.optional().orElse(AccountSettings())

    private fun requireMember(tenantId: String, principal: HostedPrincipal, lock: Boolean) {
        // A key belongs to a program. Its administrators give it its name, and it has nothing to set (PD-23).
        if (principal.isService) throw AccountFailure(403, "forbidden", "A service principal has no personal settings.")
        val memberships = jdbc.sql("""
            SELECT workspace_id FROM workspace_memberships
             WHERE tenant_id = :tenantId AND issuer = :issuer AND subject = :subject ORDER BY workspace_id
        """.trimIndent() + if (lock) " FOR SHARE" else "").account(principal).param("tenantId", tenantId)
            .query(String::class.java).list()
        if (memberships.isEmpty()) throw AccountFailure(404, "not_found", "The requested resource was not found.")
    }

    private fun JdbcClient.StatementSpec.account(principal: HostedPrincipal) =
        param("issuer", principal.issuer).param("subject", principal.subject)

    internal companion object {
        const val CHOSEN_NAME = "chosenName"
        const val FIRST_MODEL = "firstModel"
        const val FORMATS = "formats"
    }
}
