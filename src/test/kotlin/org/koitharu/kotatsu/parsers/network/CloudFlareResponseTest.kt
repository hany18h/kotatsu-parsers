package org.koitharu.kotatsu.parsers.network

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class CloudFlareResponseTest {
	private fun detect(body: String): Int = Response.Builder()
		.request(Request.Builder().url("https://example.org/").build())
		.protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
		.header("Server", "cloudflare").body(body.toResponseBody()).build()
		.use(CloudFlareHelper::checkResponseForProtection)

	@Test fun distinguishesTranslatedVerificationFromDenialAndOrdinaryForbidden() {
		assertEquals(CloudFlareHelper.PROTECTION_CAPTCHA, detect("<title>لحظة...</title>Cloudflare"))
		assertEquals(CloudFlareHelper.PROTECTION_BLOCKED,
			detect("<title>Attention Required! | Cloudflare</title>Sorry, you have been blocked"))
		assertEquals(CloudFlareHelper.PROTECTION_NOT_DETECTED, detect("Forbidden"))
	}
}
