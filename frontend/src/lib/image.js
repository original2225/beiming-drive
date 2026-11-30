/**
 * 头像上传前的统一处理。
 *
 * 背景：三个入口（个人信息页 / 侧栏 / 首页）各自卡「1 MB + 格式白名单」，
 * 手机拍的图基本 2–5 MB，一律被前端拦下，用户只看到一句「图片不能超过 1 MB」，
 * 等于头像永远换不了。现在改成：格式守在白名单里，大图先缩到 512px 的 WebP
 * 再上传，用户挑什么图都能用，服务端收到的也不再是几 MB 的原图。
 *
 * 返回一个 File，可直接 append 进 FormData。
 */

const MAX_INPUT_BYTES = 20 * 1024 * 1024; // 超过 20 MB 基本不是头像，挡掉避免卡死页面
const KEEP_AS_IS_BYTES = 512 * 1024; // 已经很小就不再压，不给用户无谓降质
const MAX_SIDE = 512;

export async function prepareAvatar(file) {
  if (!file) throw new Error('没有选择图片');
  if (!/^image\/(png|jpeg|webp|gif)$/i.test(file.type)) {
    throw new Error('只支持 PNG / JPEG / WebP / GIF 图片');
  }
  if (file.size > MAX_INPUT_BYTES) {
    throw new Error('图片不能超过 20 MB');
  }
  if (file.size <= KEEP_AS_IS_BYTES) return file;

  let bitmap;
  try {
    bitmap = await createImageBitmap(file);
  } catch (e) {
    // 浏览器解不开（少见编码或图本身损坏）：原样交给后端，让它按魔术字节判
    return file;
  }

  const scale = Math.min(1, MAX_SIDE / Math.max(bitmap.width, bitmap.height));
  const width = Math.max(1, Math.round(bitmap.width * scale));
  const height = Math.max(1, Math.round(bitmap.height * scale));

  const canvas = document.createElement('canvas');
  canvas.width = width;
  canvas.height = height;
  canvas.getContext('2d').drawImage(bitmap, 0, 0, width, height);
  if (bitmap.close) bitmap.close();

  // 优先 WebP：体积小且保得住透明通道
  const webp = await toBlob(canvas, 'image/webp', 0.9);
  if (webp) return new File([webp], 'avatar.webp', { type: 'image/webp' });

  // 浏览器不支持 WebP 编码时退回 JPEG —— JPEG 没有透明，先铺白底免得变黑块
  const flat = document.createElement('canvas');
  flat.width = width;
  flat.height = height;
  const fctx = flat.getContext('2d');
  fctx.fillStyle = '#ffffff';
  fctx.fillRect(0, 0, width, height);
  fctx.drawImage(canvas, 0, 0);
  const jpeg = await toBlob(flat, 'image/jpeg', 0.9);
  if (jpeg) return new File([jpeg], 'avatar.jpg', { type: 'image/jpeg' });

  return file;
}

function toBlob(canvas, type, quality) {
  return new Promise((resolve) => canvas.toBlob((b) => resolve(b), type, quality));
}
