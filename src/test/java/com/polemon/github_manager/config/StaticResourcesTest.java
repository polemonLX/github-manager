package com.polemon.github_manager.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.thymeleaf.autoconfigure.ThymeleafAutoConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.web.servlet.resource.ResourceUrlEncodingFilter;
import org.springframework.web.servlet.resource.ResourceUrlProvider;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The CSS and JS are linked with a hash of their content in the URL, so a new
 * release is never served the old files from a cache (Cloudflare keeps them
 * for hours).
 */
class StaticResourcesTest {

    /**
     * Spring MVC and Thymeleaf, configured by the app's own {@code application.yml}.
     */
    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class, ThymeleafAutoConfiguration.class));

    @Test
    void theScriptAndStylesheetUrlsCarryAHashOfTheirContent() {
        runner.run(context -> {
            ResourceUrlProvider urls = context.getBean(ResourceUrlProvider.class);

            assertThat(urls.getForLookupPath("/js/app.js")).matches("/js/app-[0-9a-f]{32}\\.js");
            assertThat(urls.getForLookupPath("/css/app.css")).matches("/css/app-[0-9a-f]{32}\\.css");
            assertThat(urls.getForLookupPath("/svg/tag.svg")).isEqualTo("/svg/tag.svg");
            assertThat(context.getBean("resourceUrlEncodingFilter", FilterRegistrationBean.class).getFilter())
                    .isInstanceOf(ResourceUrlEncodingFilter.class);
        });
    }

}
