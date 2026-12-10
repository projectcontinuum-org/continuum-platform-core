package org.projectcontinuum.core.cluster.manager.controller

import io.swagger.v3.oas.annotations.Hidden
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping

// SPA fallback controller for the management UI.
// Forwards any /ui/ sub-route that doesn't match a static file to index.html
// so that React Router can handle client-side routing.
@Hidden
@Controller
class UiFallbackController {

  // A Spring MVC view-name forwarding method must return the constant view name as a String;
  // the framework's view-resolution contract does not allow replacing it with a property or a wrapper.
  @Suppress("FunctionOnlyReturningConstant")
  @GetMapping("/ui", "/ui/", "/ui/{path:[^\\.]*}", "/ui/{path:[^\\.]*}/{subpath:[^\\.]*}")
  fun forwardToUi(): String = "forward:/ui/index.html"
}
