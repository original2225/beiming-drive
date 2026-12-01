package games.beiming.drive.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 给 /dav/** 的所有响应补上 {@code DAV: 1,2}。
 *
 * <p>为什么不写在 handler 里：Spring 对 OPTIONS 有内置处理（{@code HttpOptionsHandler}，
 * 会回 Allow / Accept-Patch），即使把 {@code spring.mvc.dispatch-options-request} 打开，
 * OPTIONS 也常常轮不到我们的方法。而 WebDAV 客户端**正是靠 OPTIONS 响应里的 DAV 头**
 * 判断「这个地址是不是 WebDAV 服务」的，没有它就当普通网站处理了。
 * 用过滤器统一加，绕开 MVC 的分发细节。
 */
@Component
public class DavHeaderFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (req.getRequestURI() != null && req.getRequestURI().startsWith("/dav/")) {
            // 只声明 class 1。写 "1,2" 等于告诉客户端「我支持 LOCK」，
            // 而写操作是故意不做的，Windows 挂载时会去 LOCK 然后失败。
            res.setHeader("DAV", "1");
            res.setHeader("MS-Author-Via", "DAV");
        }
        chain.doFilter(req, res);
    }
}
