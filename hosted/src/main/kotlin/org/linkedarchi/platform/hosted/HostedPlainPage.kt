package org.linkedarchi.platform.hosted

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.util.HtmlUtils

/**
 * The pages the server renders itself, without script: the invitation pages, the signed-out page and the page of a
 * sign-in that did not succeed. A person needs only a browser to read them. They share one stylesheet, which the
 * invitation pages serve.
 */
internal object HostedPlainPage {
    private val html: MediaType = MediaType.parseMediaType("text/html; charset=UTF-8")

    private val csp = listOf(
        "default-src 'none'", "style-src 'self'", "img-src data:", "form-action 'self'", "base-uri 'none'",
        "frame-ancestors 'none'",
    ).joinToString("; ")

    /**
     * The headers of a plain page and of a redirect from one. They keep the page out of caches, and keep its
     * address, which may hold an invitation's token, out of the Referer of the requests that follow.
     */
    fun headers() = HttpHeaders().apply {
        setCacheControl(CacheControl.noStore())
        set("Referrer-Policy", "no-referrer")
        set("Content-Security-Policy", csp)
    }

    /** Renders a page with [title] as its heading. [body] is HTML: escape text in it with [e]. */
    fun render(request: HttpServletRequest, status: HttpStatus, title: String, body: String): ResponseEntity<String> =
        ResponseEntity.status(status).headers(headers()).contentType(html).body(buildString {
            append("<!doctype html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n")
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<link rel=\"icon\" href=\"data:,\">\n")
            append("<link rel=\"stylesheet\" href=\"${e(request.contextPath)}/invitations/invitation.css\">\n")
            append("<title>${e(title)} · Linked.Archi</title>\n</head>\n<body>\n<main>\n<h1>${e(title)}</h1>\n")
            append(body)
            append("\n</main>\n</body>\n</html>\n")
        })

    /** Escapes [text] for HTML content and attribute values. */
    fun e(text: String): String = HtmlUtils.htmlEscape(text, "UTF-8")
}
