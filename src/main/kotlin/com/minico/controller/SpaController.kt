package com.minico.controller

// SPA route fallback is handled by the PathResourceResolver in WebConfig.
// No controller needed here — Spring MVC falls through to the resource handler
// when no @RequestMapping matches, and the resolver serves index.html for
// extension-less paths.
