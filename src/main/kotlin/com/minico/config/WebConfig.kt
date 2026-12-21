package com.minico.config

import org.springframework.context.annotation.Configuration
import org.springframework.core.io.Resource
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.resource.PathResourceResolver

@Configuration
class WebConfig : WebMvcConfigurer {
    override fun addResourceHandlers(registry: ResourceHandlerRegistry) {
        registry
            .addResourceHandler("/**")
            .addResourceLocations("classpath:/static/")
            .resourceChain(true)
            .addResolver(
                object : PathResourceResolver() {
                    override fun getResource(
                        resourcePath: String,
                        location: Resource,
                    ): Resource? {
                        val resource = super.getResource(resourcePath, location)
                        // Only fall back to index.html for paths that look like SPA routes
                        // (no file extension) — never fall back for API or asset paths
                        if (resource != null) return resource
                        val hasExtension = resourcePath.substringAfterLast('/').contains('.')
                        if (hasExtension) return null
                        return location
                            .createRelative("index.html")
                            .takeIf { it.exists() && it.isReadable }
                    }
                },
            )
    }
}
