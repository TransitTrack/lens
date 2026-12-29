package eu.transittrack.rider

import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.filter.ShallowEtagHeaderFilter
import org.springframework.web.servlet.config.annotation.CorsRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role

/** HTTP behaviour of `/rider/v1` only; the dispatcher API is untouched. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnRole(Role.API)
class RiderWebConfiguration : WebMvcConfigurer {
    /** The installed app calls from its own origin (`capacitor://localhost`). The data is public and needs no credentials. */
    override fun addCorsMappings(registry: CorsRegistry) {
        registry
            .addMapping("/rider/**")
            .allowedOrigins("*")
            .allowedMethods("GET")
            // The server's clock: vehicle positions are dated by it, and a phone's own clock can be wrong.
            .exposedHeaders("Date")
            .maxAge(CORS_MAX_AGE_SEC)
    }

    /**
     * ETags from the response body, so they also change when a revision is derived again. Weak ones: Tomcat
     * doesn't compress a response with a strong ETag. `no-store` responses are left alone.
     */
    @Bean
    fun riderEtagFilter(): FilterRegistrationBean<ShallowEtagHeaderFilter> =
        FilterRegistrationBean(ShallowEtagHeaderFilter().apply { isWriteWeakETag = true }).apply { addUrlPatterns("/rider/v1/*") }

    private companion object {
        const val CORS_MAX_AGE_SEC = 3_600L
    }
}
