// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import java.net.URI
import java.util.Locale

/**
 * Whether a request may be served, from its request line and three headers. Pure: the same
 * request gives the same answer. Checks in this order: the form of the URI, Host, Origin, the
 * method, the path, then Sec-Fetch-Site for the data only.
 */
internal object RequestGuard {
    const val BAD_REQUEST = 400
    const val FORBIDDEN = 403
    const val NOT_FOUND = 404
    const val METHOD_NOT_ALLOWED = 405
    const val METHOD = "GET"

    /**
     * What the guard looks at. Each header with all its values, as they came; an empty list if the
     * request does not have it.
     */
    class Request(
        val method: String,
        val uri: URI,
        val host: List<String>,
        val origin: List<String>,
        val fetchSite: List<String>,
    )

    /** The status of the refusal, or null if the request may be served by the server on [port]. */
    fun refusal(request: Request, port: Int): Int? {
        val route = Route.of(request.uri.rawPath)
        val host = request.host.singleOrNull()?.takeIf { hostAllowed(it, port) }
        return when {
            // An absolute URI, or one with an authority such as //app.js.
            request.uri.isAbsolute || request.uri.rawAuthority != null -> BAD_REQUEST
            host == null -> FORBIDDEN
            !originAllowed(request.origin, host) -> FORBIDDEN
            request.method != METHOD -> METHOD_NOT_ALLOWED
            route == null -> NOT_FOUND
            route.resource == null && !fetchSiteAllowed(request.fetchSite) -> FORBIDDEN
            else -> null
        }
    }

    // The only value of Host: the address or localhost with the port. A page that reaches the port
    // under another name, as with DNS rebinding, sends that name.
    private fun hostAllowed(value: String, port: Int): Boolean =
        value == "127.0.0.1:$port" || ascii(value) && value.lowercase(Locale.ROOT) == "localhost:$port"

    // None, or exactly one value: the page itself, under the name in [host], as a browser writes
    // an origin. 127.0.0.1 and localhost are two origins.
    private fun originAllowed(values: List<String>, host: String): Boolean =
        values.isEmpty() || values.singleOrNull() == "http://" + host.lowercase(Locale.ROOT)

    // None, or exactly one value that says the page itself or the user asked.
    private fun fetchSiteAllowed(values: List<String>): Boolean =
        values.isEmpty() || values.singleOrNull().let { it == "same-origin" || it == "none" }

    private fun ascii(value: String): Boolean = value.all { it in ' '..'~' }
}
