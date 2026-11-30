/**
 * 渲染器的单元自测。不是正式测试框架，就是一个能在 node 里跑的断言脚本：
 * 验证转义、XSS 防护、表格/代码块/容器/列表这些真实文档用到的语法。
 */
import { renderMarkdown, esc } from '../src/markdown.js';

let pass = 0, fail = 0;
function ok(name, cond, extra) {
  if (cond) { pass++; }
  else { fail++; console.log('❌ ' + name + (extra ? '\n   ' + extra : '')); }
}

const ctx = {};

// ── 1. 安全：原始 HTML 必须被转义，不能执行 ──
{
  const html = renderMarkdown('<script>alert(1)</script>', ctx);
  ok('script 被转义', html.includes('&lt;script&gt;') && !html.includes('<script>'), html);
}
{
  const html = renderMarkdown('<img src=x onerror="alert(1)">', ctx);
  // 关键：整段被转义成文本（&lt;img ...），所以不会生成 <img> 元素。
  // 断言要检查「没有生成真实标签」，而不是「字符串里不含 onerror」——
  // 转义后的文本里出现 onerror= 是安全的，它只是可见字符。
  ok('没有生成真实 img 标签', !/<img[^>]/i.test(html.replace(/&lt;[^&]*&gt;/g, '')), html);
  ok('尖括号被转义', html.includes('&lt;img'), html);
}
{
  const html = renderMarkdown('[点我](javascript:alert(1))', ctx);
  ok('javascript: 链接被拦', !html.includes('javascript:'), html);
}
{
  const html = renderMarkdown('[点我](https://ok.com)', ctx);
  ok('https 链接放行', html.includes('href="https://ok.com"'), html);
}

// ── 2. 围栏代码块：里面的 markdown 不能生效 ──
{
  const src = '```text\n/register 密码 **不要** 加粗\n```';
  const html = renderMarkdown(src, ctx);
  ok('代码块保留原文', html.includes('/register 密码 **不要** 加粗'), html);
  ok('代码块不渲染加粗', !html.includes('<strong>'), html);
}
{
  const html = renderMarkdown('```java\nif (a < b) {}\n```', ctx);
  ok('代码块内 < 被转义', html.includes('a &lt; b'), html);
}

// ── 3. 表格 ──
{
  const src = '| 名称 | 端口 |\n|---|---|\n| 生存服 | 25588 |';
  const html = renderMarkdown(src, ctx);
  ok('表格生成', html.includes('<table') && html.includes('<th>名称</th>'), html);
  ok('表格单元格', html.includes('<td>25588</td>'), html);
}

// ── 4. ::: 容器 ──
{
  const src = '::: tip 温馨提示\n内容\n:::';
  const html = renderMarkdown(src, ctx);
  ok('tip 容器', html.includes('md-tip') && html.includes('温馨提示'), html);
}

// ── 5. 列表 ──
{
  const src = '- 第一项\n- 第二项';
  const html = renderMarkdown(src, ctx);
  ok('无序列表', (html.match(/<li>/g) || []).length === 2, html);
}
{
  const src = '1. 第一步\n2. 第二步';
  const html = renderMarkdown(src, ctx);
  ok('有序列表', html.includes('<ol'), html);
}

// ── 6. 标题与锚点 ──
{
  const anchors = [];
  const html = renderMarkdown('# 大标题\n## 小标题', { onAnchor: (a) => anchors.push(a) });
  ok('h1/h2', html.includes('<h1') && html.includes('<h2'), html);
  ok('锚点收集', anchors.length === 2 && anchors[1].text === '小标题', JSON.stringify(anchors));
}

// ── 7. 图片：src 走 resolveAsset ──
{
  const html = renderMarkdown('![图](/img/a.webp)', { resolveAsset: (s) => '/api/x?p=' + s });
  ok('图片走自定义解析', html.includes('/api/x?p=/img/a.webp'), html);
  ok('图片 lazy', html.includes('loading="lazy"'), html);
}
{
  const html = renderMarkdown('![图](javascript:alert(1))', ctx);
  // 现在找不到真图会输出占位条，但关键仍是「没有生成 <img> 元素」——
  // 占位条是 span，不会发起任何请求，也就不可能执行 javascript:
  ok('危险协议不生成 img', !/<img/i.test(html), html);
  ok('危险协议不产生 href', !/href\s*=\s*["']javascript/i.test(html), html);
}

// ── 8. 行内代码里的星号不该变粗体 ──
{
  const html = renderMarkdown('用 `a*b*c` 表示', ctx);
  ok('行内代码保护', html.includes('<code>a*b*c</code>') && !html.includes('<em>'), html);
}

// ── 9. 引用 ──
{
  const html = renderMarkdown('> 这是引用', ctx);
  ok('引用块', html.includes('<blockquote'), html);
}

// ── 10. 真实文档片段 ──
{
  const src = [
    '# 如何加入服务器',
    '',
    '我们拥有专用的**北冥云盘**用于下载客户端',
    '',
    '**北冥云盘链接**：[`https://x.com/s/QktY`](https://x.com/s/QktY)',
    '',
    '如果觉得下载太慢，请参考[`下载加速指南`](/1-基本信息/1.6-如何加速下载云盘资源)',
  ].join('\n');
  const html = renderMarkdown(src, { resolveLink: (h) => (h.startsWith('http') ? h : '') });
  ok('真实文档：标题', html.includes('如何加入服务器'), html);
  ok('真实文档：加粗', html.includes('<strong>北冥云盘</strong>'), html);
  ok('真实文档：外链', html.includes('href="https://x.com/s/QktY"'), html);
  ok('真实文档：找不到的内链退化成文本', !html.includes('[`下载加速指南`]'), html);
}

// ── 11. esc 基础 ──
ok('esc 转义五字符', esc('<>&"\'') === '&lt;&gt;&amp;&quot;&#39;', esc('<>&"\''));

console.log(`\n通过 ${pass} 项，失败 ${fail} 项`);
process.exit(fail ? 1 : 0);