package io.rulesassistant.bgra.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import org.springframework.http.CacheControl
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.resource.PathResourceResolver
import java.time.Duration

/**
 * Serves the built Vue app from [staticDir], so one origin (and on AWS one
 * Lambda function behind CloudFront) carries both the frontend and the API.
 *
 * Hashed build assets are immutable and cached hard; everything else —
 * index.html above all, which names those hashed files — is revalidated on
 * every load. Unknown paths outside `/api` get index.html, so Vue Router deep
 * links such as `/jatek/<uuid>` work on a fresh load.
 */
@Configuration
class SpaConfig(@Value("\${app.static-dir:}") private val staticDir: String) : WebMvcConfigurer {

    override fun addResourceHandlers(registry: ResourceHandlerRegistry) {
        if (staticDir.isBlank()) return
        val location = "file:" + staticDir.trimEnd('/') + "/"

        registry.addResourceHandler("/assets/**")
            .addResourceLocations(location + "assets/")
            .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable())

        registry.addResourceHandler("/**")
            .addResourceLocations(location)
            .setCacheControl(CacheControl.noCache())
            .resourceChain(true)
            .addResolver(object : PathResourceResolver() {
                override fun getResource(resourcePath: String, location: Resource): Resource? {
                    val requested = location.createRelative(resourcePath)
                    if (requested.exists() && requested.isReadable) return requested
                    // API and internal paths must 404 rather than turn into the app shell.
                    if (resourcePath.startsWith("api/") || resourcePath.startsWith("events") ||
                        resourcePath.startsWith("actuator/") || resourcePath.startsWith("assets/")
                    ) {
                        return null
                    }
                    return FileSystemResource(staticDir.trimEnd('/') + "/index.html").takeIf { it.exists() }
                }
            })
    }
}
