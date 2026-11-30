/**
 * 二维码生成。
 *
 * 为什么自己打包而不是用在线二维码接口：网盘最终是部署在服务器上、给管理员和
 * 普通用户通过网站访问的，一旦服务器在内网或断外网，走外部接口的二维码就全废了。
 * `qrcode` 是纯 JS、无原生依赖，打进 bundle 后离线可用。
 *
 * 用动态 import：那 40KB 只在真正打开分享面板时才下载，首页首屏不为它买单。
 *
 * @param {string} text 要编码的内容（这里是分享页链接）
 * @param {number} size 图片边长（像素），默认 200
 * @returns {Promise<string>} data:image/png;base64,… 可以直接塞进 <img src>
 */
export async function qrDataUrl(text, size = 200) {
  if (!text) return ''
  const { default: QRCode } = await import('qrcode')
  return QRCode.toDataURL(text, {
    width: size,
    margin: 1,
    errorCorrectionLevel: 'M',
    // 深色不取纯黑：和站内其它图形保持同一个中性色，小尺寸也更好扫
    color: { dark: '#1f2430', light: '#ffffff' },
  })
}

/**
 * 拼分享直链。
 *
 * 直链和分享页的区别：分享页是要在浏览器里打开、再点下载的 HTML；
 * 直链直接返回文件字节，可以原样粘进多线程下载器。
 *
 * 目录没有直链 —— 后端的 /dl 只对单个文件有效，目录得先打开分享页再挑文件。
 *
 * 有提取码时把码放进查询参数：下载器没法弹框让人输密码，这是必要的妥协。
 * 代价是这个 URL 里带着提取码明文，所以 UI 上必须提示「只发给可信的人」。
 */
export function directLink(share, kind, password) {
  if (kind === 'dir') return ''
  const base = `${location.origin}/api/share/${share.id}/dl`
  return password ? `${base}?password=${encodeURIComponent(password)}` : base
}
