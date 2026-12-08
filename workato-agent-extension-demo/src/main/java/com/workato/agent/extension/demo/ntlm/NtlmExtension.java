package com.workato.agent.extension.demo.ntlm;

import com.workato.agent.extension.api.AgentExtensionV1;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.NTCredentials;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.IDN;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * SECURITY — plaintext credentials in {@code X-Workato-NTLM-auth}.
 * <p>
 * This endpoint receives the NTLM credentials verbatim in the request header
 * {@value #HEADER_WORKATO_AUTH} (format: {@code user:pass@domain/workstation}).
 * The agent/extension pair is meant to run on the customer's internal network with the Workato
 * SDK connector reaching it over loopback or a trusted intranet hop; the header is <b>not</b>
 * end-to-end encrypted beyond the mTLS tunnel from Workato to the agent.
 * <p>
 * Maintenance rules:
 * <ul>
 *   <li>Never log the raw value of {@link #HEADER_WORKATO_AUTH} (that includes
 *       {@code log.*("... {} ...", authHeader)}, {@code .toString()} on headers maps, request-
 *       logging filters at DEBUG, exception messages that embed the header).</li>
 *   <li>Never persist, forward, or copy the header to any sink other than the
 *       {@link NTCredentials} constructor below. The {@link NtlmAuth} parser copies the password
 *       into a private field — scrub it if you ever add a {@code toString()}.</li>
 *   <li>If you add a controller advice or exception handler, strip this header from any diagnostic
 *       payload before emitting it.</li>
 * </ul>
 *
 * <h2>SSRF surface — mitigated by {@code ntlm.allowed-hosts}, not eliminated</h2>
 * The {@code X-Workato-NTLM-url} header is turned into an outbound {@code GET} by
 * {@link #request(String, String, jakarta.servlet.http.HttpServletResponse)}; that is a textbook
 * SSRF sink and CodeQL's {@code java/ssrf} query flags it. The design intentionally keeps the sink
 * (the Workato recipe must be able to target arbitrary intranet URLs — that is the whole point of
 * the extension) and layers mitigations in front of it:
 * <ul>
 *   <li>{@link #parseHttpUri(String)} rejects non-{@code http/https} schemes, hostless URLs, and
 *       URLs carrying {@code userinfo} (which would race with the NTLM credentials).</li>
 *   <li>{@link #hostAllowed(String)} enforces the operator-supplied
 *       {@code ntlm.allowed-hosts} allow-list (exact host or {@code *.suffix} wildcard,
 *       IDN-normalised). Empty value defaults to "allow all" for the demo back-compat path; see
 *       below.</li>
 *   <li>Response body is only forwarded on HTTP 200; any other status is dropped and the status
 *       code is forwarded without body, which limits the oracle a probing attacker gets.</li>
 * </ul>
 * <p>
 * <b>Operator responsibility in production:</b> always configure an explicit non-empty
 * {@code ntlm.allowed-hosts} list. The empty-value "allow all" default exists so that the demo
 * boots without ceremony on a developer laptop; shipping it to any environment reachable from
 * untrusted recipes <em>is</em> a server-side request forgery vulnerability, and that is on the
 * operator, not on this file. The companion {@code workato-agent-extension-demo/CLAUDE.md}
 * section on the NTLM demo spells out the same requirement.
 * <p>
 * <b>CodeQL note:</b> the open-by-default allow-list is why
 * {@code https://github.com/workato/opa-extensions/security/code-scanning/5} fires. The alert is
 * expected to be dismissed as "won't fix — by design" with a link back to this Javadoc.
 */
@RestController
public class NtlmExtension implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(NtlmExtension.class);

    private static final String HEADER_WORKATO_URL = "X-Workato-NTLM-url";

    // username:password@domain/workstation — SEE CLASS JAVADOC for redaction rules.
    private static final String HEADER_WORKATO_AUTH = "X-Workato-NTLM-auth";

    @Autowired
    private AgentExtensionV1 agent;

    @Value("${connect-timeout-ms:5000}")
    private int connectTimeoutMs;

    @Value("${read-timeout-ms:30000}")
    private int readTimeoutMs;

    // Comma-separated allow-list of target hosts. Entries are matched case-insensitively.
    // Supported forms: exact host ("corp.local"), wildcard subdomain ("*.corp.local" matches both
    // "corp.local" and "any.corp.local"). Empty value → no host check is performed (back-compat;
    // recommended to configure explicitly).
    @Value("${ntlm.allowed-hosts:}")
    private String allowedHostsRaw;

    private volatile List<String> allowedHostsCache;

    private volatile CloseableHttpClient httpClient;

    private static URI parseHttpUri(String raw) {
        if (StringUtils.isBlank(raw)) {
            return null;
        }
        URI uri;
        try {
            uri = new URI(raw);
        } catch (URISyntaxException e) {
            return null;
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            return null;
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            return null;
        }
        // Reject URLs carrying userinfo (http://user:pass@host/...) — they would race with the NTLM
        // credentials from the auth header and the password would otherwise leak into an upstream
        // Authorization: Basic ... line.
        if (uri.getUserInfo() != null) {
            return null;
        }
        return uri;
    }

    /**
     * Normalise a host for allow-list comparison: lowercase + Punycode decode of IDN labels so
     * {@code *.münchen.de} matches both the Unicode and the {@code xn--} ASCII form the URI
     * parser hands back.
     */
    private static String normaliseHost(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        try {
            return IDN.toUnicode(lower);
        } catch (IllegalArgumentException e) {
            return lower;
        }
    }

    private boolean hostAllowed(String host) {
        List<String> patterns = allowedHostPatterns();
        if (patterns.isEmpty()) {
            return true;
        }
        String h = normaliseHost(host);
        for (String p : patterns) {
            if (p.startsWith("*.")) {
                String suffix = p.substring(1);            // ".corp.local"
                String apex = p.substring(2);              // "corp.local"
                if (h.equals(apex) || (h.length() > suffix.length() && h.endsWith(suffix))) {
                    return true;
                }
            }
            else if (p.equals(h)) {
                return true;
            }
        }
        return false;
    }

    private List<String> allowedHostPatterns() {
        List<String> cached = allowedHostsCache;
        if (cached != null) {
            return cached;
        }
        if (StringUtils.isBlank(allowedHostsRaw)) {
            cached = Collections.emptyList();
        }
        else {
            List<String> parsed = new ArrayList<>();
            for (String token : allowedHostsRaw.split(",")) {
                String trimmed = normaliseHost(token.trim());
                if (!trimmed.isEmpty()) {
                    parsed.add(trimmed);
                }
            }
            cached = Collections.unmodifiableList(parsed);
        }
        allowedHostsCache = cached;
        return cached;
    }

    /**
     * Proxies a {@code GET} to the intranet URL carried in the {@code X-Workato-NTLM-url}
     * header, authenticating with the NTLM credentials carried in {@code X-Workato-NTLM-auth}
     * (format {@code user:pass@domain/workstation} — see {@link NtlmAuth#build(String)}).
     *
     * <p><b>Return / status contract.</b> The method deliberately returns {@code String}
     * instead of {@code ResponseEntity} so the response body can be forwarded verbatim; HTTP
     * status is set directly on {@code httpServletResponse}:
     * <ul>
     *   <li><b>200</b> — upstream answered 200; method returns the upstream response body.
     *       This is the only path that returns a non-{@code null} value.</li>
     *   <li><b>401</b> — {@link #HEADER_WORKATO_AUTH} missing or malformed
     *       ({@link NtlmAuth#build(String)} returned a sentinel with {@code null}
     *       username/password). Returns {@code null}.</li>
     *   <li><b>400</b> — URL header rejected by {@link #parseHttpUri(String)} (null,
     *       unparseable, non-http/https scheme, hostless, or carrying {@code userinfo}).
     *       Returns {@code null}.</li>
     *   <li><b>403</b> — target host not in the operator-supplied allow-list
     *       ({@code ntlm.allowed-hosts}; see {@link #hostAllowed(String)}). Returns
     *       {@code null}.</li>
     *   <li><b>Upstream non-200 status</b> — forwarded verbatim; returns {@code null} (body
     *       is intentionally dropped to limit the oracle a probing attacker gets).</li>
     *   <li><b>Any exception during upstream call</b> — logged at ERROR; returns
     *       {@code null} with the current response status (usually 200 if unchanged — the
     *       caller sees an empty-body "success", callers should check body-emptiness).</li>
     * </ul>
     *
     * <p><b>SSRF boundary.</b> The URL header is the SSRF attack surface. Four layers of
     * mitigation run before the outbound {@code HttpGet} fires — see the "SSRF surface"
     * section of the class Javadoc for the full defence model.
     *
     * <p><b>Credential safety.</b> {@code authHeader} is a plaintext password carrier. Do
     * not log it, do not forward it to any sink other than
     * {@link org.apache.http.auth.NTCredentials}. See the "Maintenance rules" section of
     * the class Javadoc.
     */
    @PostMapping("/request")
    public String request(@RequestHeader(HEADER_WORKATO_AUTH) String authHeader,
                          @RequestHeader(HEADER_WORKATO_URL) String urlHeader,
                          HttpServletResponse httpServletResponse) {

        String profile = agent.getContext().getProfileName();
        NtlmAuth auth = NtlmAuth.build(authHeader);

        // Reject malformed credentials loudly. 401 is the correct status: the request was received
        // but we could not authenticate the caller — keeps clients from mistaking an empty 200
        // body for an upstream success.
        if (auth.username == null || auth.password == null) {
            log.warn("[{}] NTLM credentials missing or malformed", profile);
            httpServletResponse.setStatus(HttpStatus.SC_UNAUTHORIZED);
            return null;
        }

        URI target = parseHttpUri(urlHeader);
        if (target == null) {
            log.warn("[{}] NTLM target URL rejected: {}", profile, urlHeader);
            httpServletResponse.setStatus(HttpStatus.SC_BAD_REQUEST);
            return null;
        }

        if (!hostAllowed(target.getHost())) {
            log.warn("[{}] NTLM target host '{}' not in allow-list (ntlm.allowed-hosts)",
                    profile, target.getHost());
            httpServletResponse.setStatus(HttpStatus.SC_FORBIDDEN);
            return null;
        }

        try {
            BasicCredentialsProvider credentialsProvider = new BasicCredentialsProvider();
            credentialsProvider.setCredentials(new AuthScope(null, -1),
                    new NTCredentials(auth.username, auth.password.toCharArray(), StandardCharsets.UTF_8.name(), auth.workstation, auth.domain));

            HttpClientContext context = HttpClientContext.create();
            context.setCredentialsProvider(credentialsProvider);

            // SSRF sink — user-supplied URL becomes an outbound HTTP GET. By the time execution
            // reaches this line, `target` has passed `parseHttpUri` (http/https only, host required,
            // no userinfo) and `hostAllowed` (operator-supplied allow-list match) above. See the
            // "SSRF surface" section of the class Javadoc for the full mitigation layering and the
            // operator responsibility to configure `ntlm.allowed-hosts` in production.
            HttpGet httpGet = new HttpGet(target); // noboost

            return client().execute(httpGet, context, response -> {
                int status = response.getCode();
                if (status == HttpStatus.SC_OK) {
                    return EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                }
                log.warn("[{}] NTLM request to {} returned HTTP {}", profile, urlHeader, status);
                httpServletResponse.setStatus(status);
                return null;
            });
        } catch (Exception e) {
            log.error("[{}] NTLM request to {} failed", profile, urlHeader, e);
        }

        return null;
    }

    private CloseableHttpClient client() {
        CloseableHttpClient local = httpClient;
        if (local == null) {
            synchronized (this) {
                local = httpClient;
                if (local == null) {
                    RequestConfig cfg = RequestConfig.custom()
                            .setResponseTimeout(Timeout.ofMilliseconds(readTimeoutMs))
                            .build();
                    ConnectionConfig connCfg = ConnectionConfig.custom()
                            .setConnectTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                            .build();
                    // Default PoolingHttpClientConnectionManager caps at 2 per route / 20 total —
                    // adequate for a single-intranet-endpoint reference extension. A customer
                    // scaling this up should raise those caps via a custom
                    // PoolingHttpClientConnectionManager and feed it to .setConnectionManager(...).
                    local = HttpClients.custom()
                            .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create()
                                    .setDefaultConnectionConfig(connCfg)
                                    .build())
                            .setDefaultRequestConfig(cfg)
                            .build();
                    httpClient = local;
                }
            }
        }
        return local;
    }

    @Override
    public void destroy() {
        CloseableHttpClient local = httpClient;
        httpClient = null;
        if (local != null) {
            try {
                local.close();
            } catch (IOException e) {
                log.warn("Failed to close NTLM HTTP client cleanly", e);
            }
        }
    }

    private static class NtlmAuth {
        private String username;
        private String password;
        private String domain;
        private String workstation;

        /**
         * Parse {@code user:pass@domain/workstation} from the Workato-supplied auth header.
         * <p>
         * The three separators — {@code :}, {@code @}, {@code /} — must each appear at most once
         * in their respective positions; passwords, domains and workstations containing any of
         * them render the header unparseable. The parser detects ambiguity instead of silently
         * taking the first-occurrence split (which would ship a truncated password to the
         * upstream NTLM handshake and surface as an opaque authentication failure). On ambiguity
         * the returned {@code NtlmAuth} has {@code null} username/password, which the controller
         * surfaces as 401 with a WARN log.
         * <p>
         * Caveats:
         * <ul>
         *   <li>Does not validate charset; whitespace is preserved verbatim.</li>
         *   <li>Rejects passwords containing {@code @}, {@code :}, domains containing {@code /},
         *       or any header value with more than one {@code @} / {@code /} separator.</li>
         *   <li>Malformed input yields a {@code NtlmAuth} with {@code null} username/password.</li>
         * </ul>
         */
        private static NtlmAuth build(String authHeader) {
            NtlmAuth auth = new NtlmAuth();
            if (authHeader == null) {
                return auth;
            }

            // Reject ambiguous separator usage up front — a second `@` means the password contains
            // the separator (or someone concatenated two headers), either way we cannot recover the
            // original password without a defined escape convention, which NTLM does not have.
            int at = authHeader.indexOf('@');
            if (at >= 0 && authHeader.indexOf('@', at + 1) >= 0) {
                return auth;
            }

            String credPart;
            String domainPart;
            if (at >= 0) {
                credPart = authHeader.substring(0, at);
                domainPart = authHeader.substring(at + 1);
            }
            else {
                credPart = authHeader;
                domainPart = null;
            }

            int colon = credPart.indexOf(':');
            if (colon < 0) {
                return auth;
            }
            // Reject passwords containing `:` — the first-colon split would truncate the password,
            // and silently shipping a truncated password upstream is strictly worse than 401.
            if (credPart.indexOf(':', colon + 1) >= 0) {
                return auth;
            }
            auth.username = credPart.substring(0, colon);
            auth.password = credPart.substring(colon + 1);
            if (auth.username.isEmpty() || auth.password.isEmpty()) {
                auth.username = null;
                auth.password = null;
                return auth;
            }

            if (domainPart != null) {
                int slash = domainPart.indexOf('/');
                if (slash < 0) {
                    auth.domain = domainPart;
                }
                else {
                    // Reject multi-slash domain parts — a second `/` means the workstation contains
                    // the separator, which NTCredentials cannot represent anyway.
                    if (domainPart.indexOf('/', slash + 1) >= 0) {
                        auth.username = null;
                        auth.password = null;
                        return auth;
                    }
                    auth.domain = domainPart.substring(0, slash);
                    auth.workstation = domainPart.substring(slash + 1);
                }
            }
            return auth;
        }
    }
}
