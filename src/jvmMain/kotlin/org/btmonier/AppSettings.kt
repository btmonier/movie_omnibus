package org.btmonier

import java.io.File
import java.util.Properties

/**
 * Small runtime settings that are not database credentials. Each value is
 * resolved as environment variable, then `database.properties`, then default.
 */
object AppSettings {
    private val props: Properties? by lazy {
        val file = File("database.properties")
        if (file.exists()) Properties().apply { file.inputStream().use { load(it) } } else null
    }

    private fun setting(envName: String, propName: String): String? =
        (System.getenv(envName) ?: props?.getProperty(propName))?.trim()?.takeIf { it.isNotEmpty() }

    /** Port the web server listens on. Set `PORT` or `server.port`. */
    val port: Int by lazy {
        setting("PORT", "server.port")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8080
    }

    /**
     * Folder holding the built frontend (`index.html` and the JS bundle). When
     * unset the server looks in the Gradle build output. Set `STATIC_DIR` or
     * `server.staticDir`.
     */
    val staticDir: String? by lazy { setting("STATIC_DIR", "server.staticDir") }

    /**
     * Switches the login off. Only for running on your own machine; the server
     * otherwise refuses to start without the login settings below. Set
     * `AUTH_DISABLED=true` or `auth.disabled=true`.
     */
    val authDisabled: Boolean by lazy {
        setting("AUTH_DISABLED", "auth.disabled").equals("true", ignoreCase = true)
    }

    /** The one username allowed in. Set `AUTH_USERNAME` or `auth.username`. */
    val authUsername: String? by lazy { setting("AUTH_USERNAME", "auth.username") }

    /**
     * Bcrypt hash of the password, from `./gradlew setupLogin`. Set
     * `AUTH_PASSWORD_HASH` or `auth.passwordHash`.
     */
    val authPasswordHash: String? by lazy { setting("AUTH_PASSWORD_HASH", "auth.passwordHash") }

    /**
     * Base32 key shared with the authenticator app, from `./gradlew setupLogin`.
     * Set `AUTH_TOTP_SECRET` or `auth.totpSecret`.
     */
    val authTotpSecret: String? by lazy { setting("AUTH_TOTP_SECRET", "auth.totpSecret") }

    /**
     * Hex keys that sign and encrypt the session cookie: `openssl rand -hex 32`
     * for the signing key, `openssl rand -hex 16` for the encryption key.
     * Changing either signs every browser out. Set `SESSION_SIGN_KEY` /
     * `SESSION_ENCRYPT_KEY` or `session.signKey` / `session.encryptKey`.
     */
    val sessionSignKey: String? by lazy { setting("SESSION_SIGN_KEY", "session.signKey") }
    val sessionEncryptKey: String? by lazy { setting("SESSION_ENCRYPT_KEY", "session.encryptKey") }

    /**
     * Whether the session cookie is only sent over HTTPS. Leave on in
     * production; turn off to try the login over plain http://localhost. Set
     * `SESSION_COOKIE_SECURE=false` or `session.cookieSecure=false`.
     */
    val sessionCookieSecure: Boolean by lazy {
        !setting("SESSION_COOKIE_SECURE", "session.cookieSecure").equals("false", ignoreCase = true)
    }

    /**
     * Sales tax rate applied to purchases when none is given. Defaults to Iowa's
     * 6%. Set `DEFAULT_TAX_RATE=0.07` or `tax.rate=0.07` to change it.
     */
    val defaultTaxRate: Double by lazy {
        (System.getenv("DEFAULT_TAX_RATE") ?: props?.getProperty("tax.rate"))
            ?.trim()
            ?.toDoubleOrNull()
            ?.takeIf { it >= 0.0 && it < 1.0 }
            ?: DEFAULT_TAX_RATE
    }

    /**
     * Hours between automatic wishlist price refreshes. `0` disables the
     * background job. Set `WISHLIST_PRICE_REFRESH_HOURS` or
     * `wishlist.priceRefreshHours`.
     */
    val wishlistPriceRefreshHours: Double by lazy {
        (System.getenv("WISHLIST_PRICE_REFRESH_HOURS") ?: props?.getProperty("wishlist.priceRefreshHours"))
            ?.trim()
            ?.toDoubleOrNull()
            ?.takeIf { it >= 0.0 }
            ?: 12.0
    }

    /**
     * Items checked more recently than this many hours ago are skipped by the
     * automatic refresh.
     */
    val wishlistPriceMinAgeHours: Double by lazy {
        (System.getenv("WISHLIST_PRICE_MIN_AGE_HOURS") ?: props?.getProperty("wishlist.priceMinAgeHours"))
            ?.trim()
            ?.toDoubleOrNull()
            ?.takeIf { it >= 0.0 }
            ?: 6.0
    }

    /**
     * How recently an item must have been checked for "Refresh all prices" to
     * skip it. Lower than [wishlistPriceMinAgeHours] because pressing the
     * button means wanting fresh numbers; `0` re-checks everything. Set
     * `WISHLIST_PRICE_MANUAL_MIN_AGE_HOURS` or
     * `wishlist.priceManualMinAgeHours`.
     */
    val wishlistPriceManualMinAgeHours: Double by lazy {
        (System.getenv("WISHLIST_PRICE_MANUAL_MIN_AGE_HOURS") ?: props?.getProperty("wishlist.priceManualMinAgeHours"))
            ?.trim()
            ?.toDoubleOrNull()
            ?.takeIf { it >= 0.0 }
            ?: 1.0
    }

    /**
     * Which stores are checked for prices alongside blu-ray.com, as a
     * comma-separated list of names from [SHOPIFY_STORES]. Defaults to all of
     * them; set `WISHLIST_VENDOR_STORES` or `wishlist.vendorStores` to narrow
     * it, or to `none` to switch store price tracking off entirely without
     * losing the links already recorded.
     */
    val wishlistVendorStores: List<String> by lazy {
        val configured = (System.getenv("WISHLIST_VENDOR_STORES") ?: props?.getProperty("wishlist.vendorStores"))
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@lazy SHOPIFY_STORES.map { it.vendorName }

        if (configured.equals("none", ignoreCase = true)) emptyList()
        else configured.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    /**
     * How many pages a refresh pass fetches from any one site at once. Dial
     * down to 1 to go back to one request at a time. Set
     * `WISHLIST_PRICE_CONCURRENCY` or `wishlist.priceConcurrency`.
     */
    val wishlistPriceConcurrency: Int by lazy {
        (System.getenv("WISHLIST_PRICE_CONCURRENCY") ?: props?.getProperty("wishlist.priceConcurrency"))
            ?.trim()
            ?.toIntOrNull()
            ?.takeIf { it in 1..16 }
            ?: 4
    }
}
