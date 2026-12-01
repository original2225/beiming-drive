package games.beiming.drive.auth;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;

    public WebConfig(AuthInterceptor authInterceptor) {
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/v1/auth/login",
                        "/api/v1/auth/register",
                        // 忘记密码的人当然没 token，三条必须放行
                        "/api/v1/auth/forgot/**",
                        "/api/share/**",
                        // 游客浏览/下载公开内容：只认 is_public，不走 ACL。
                        // 必须精确到 /api/public/**，写成 /api/** 等于全站裸奔。
                        "/api/public/**",
                        // WebDAV 走 HTTP Basic，自己验身份；被拦截器拦在前面的话，
                        // 客户端只会收到一坨 JSON 41000，根本走不到 PROPFIND（2026-12-01 实测）。
                        "/dav/**"
                );
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // 2026-12-01 收紧：原来是 allowedOriginPatterns("*") + allowCredentials(true)，
        // 任何网站都能带着凭证调接口。token 走 Authorization 头、不靠 cookie，
        // 所以凭证也不需要放行；来源从 DRIVE_ALLOWED_ORIGINS 读，缺省只给本机。
        registry.addMapping("/**")
                .allowedOriginPatterns(origins())
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("Content-Disposition", "Content-Range", "Accept-Ranges", "Content-Length")
                .allowCredentials(false);
    }

    /** 逗号分隔；没配就给本机两个地址，宁可自己开 CORS 也不要全开。 */
    private static String[] origins() {
        String raw = System.getenv("DRIVE_ALLOWED_ORIGINS");
        if (raw == null || raw.isBlank()) {
            return new String[]{"http://127.0.0.1:8140", "http://localhost:8140",
                    // vite dev server，本地起前端调试要用
                    "http://127.0.0.1:5173", "http://localhost:5173"};
        }
        String[] parts = raw.split(",");
        String[] out = new String[parts.length];
        for (int i = 0; i < parts.length; i++) out[i] = parts[i].trim();
        return out;
    }
}