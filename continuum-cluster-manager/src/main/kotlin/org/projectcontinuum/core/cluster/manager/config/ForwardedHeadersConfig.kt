package org.projectcontinuum.core.cluster.manager.config

import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.web.filter.ForwardedHeaderFilter

/**
 * Honours `X-Forwarded-Prefix/Host/Proto` from the reverse proxy, so redirects (`/` → `/ui/`, Swagger UI) and the
 * OpenAPI server URL keep the external prefix. This is what `server.request.header.forwarded.strategy=framework` would
 * register, with one exception: `GET /api/v1/workbench/authorize`.
 *
 * Traefik ForwardAuth calls `/authorize` with the original request's host in `X-Forwarded-Host`, and the endpoint
 * reads that header itself. [ForwardedHeaderFilter] removes every `X-Forwarded-*` header from the request it passes on,
 * so the endpoint must bypass it, or every workbench request would be denied.
 */
@Configuration
class ForwardedHeadersConfig {

  companion object {
    const val AUTHORIZE_PATH = "/api/v1/workbench/authorize"
  }

  @Bean
  fun forwardedHeaderFilter(): FilterRegistrationBean<ForwardedHeaderFilter> {
    // The proxies in front of the cluster manager (Traefik, nginx) send the `X-Forwarded-*` headers, not the standard
    // `Forwarded` header, so the filter is told to read those. The prefix header is off by default in this constructor
    // and is needed for the `/ui/` redirects, so it is switched on explicitly.
    val filter: ForwardedHeaderFilter = object : ForwardedHeaderFilter(false) {
      override fun shouldNotFilter(request: HttpServletRequest): Boolean = request.requestURI.removePrefix(request.contextPath) == AUTHORIZE_PATH
    }.apply { setUseForwardedPrefix(true) }
    return FilterRegistrationBean(filter).apply {
      setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR)
      order = Ordered.HIGHEST_PRECEDENCE
    }
  }
}
