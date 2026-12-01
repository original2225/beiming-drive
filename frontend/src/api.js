// 后端统一响应：{ code, message, data }
const BASE = '/api/v1';

let token = localStorage.getItem('drive_token') || '';

export function getToken() {
  return token;
}

export function setToken(t) {
  token = t || '';
  if (t) localStorage.setItem('drive_token', t);
  else localStorage.removeItem('drive_token');
}

class ApiError extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

async function request(path, { method = 'GET', body, raw = false, headers = {} } = {}) {
  const h = { ...headers };
  if (token) h['Authorization'] = 'Bearer ' + token;
  let payload;
  if (body instanceof FormData) {
    payload = body;
  } else if (body !== undefined) {
    h['Content-Type'] = 'application/json';
    payload = JSON.stringify(body);
  }

  const res = await fetch(BASE + path, { method, headers: h, body: payload });
  if (raw) return res;

  let json = null;
  try {
    json = await res.json();
  } catch (e) {
    throw new ApiError(res.status, '服务端返回非 JSON');
  }
  if (!res.ok || json.code !== 0) {
    if (json.code === 41000) {
      setToken('');
    }
    throw new ApiError(json.code ?? res.status, json.message || '请求失败');
  }
  return json.data;
}

export const api = {
  // --- auth ---
  login: (email, password) => request('/auth/login', { method: 'POST', body: { email, password } }),
  register: (email, nickname, password) =>
    request('/auth/register', { method: 'POST', body: { email, nickname, password } }),
  logout: () => request('/auth/logout', { method: 'POST' }),
  me: () => request('/auth/me'),
  // 换头像：FormData 走 multipart，request 里已经识别 FormData，不要手动设 Content-Type
  profile: () => request('/auth/profile'),
  updateNickname: (nickname) => request('/auth/nickname', { method: 'PUT', body: { nickname } }),
  changePassword: (oldPassword, newPassword) =>
    request('/auth/password', { method: 'PUT', body: { oldPassword, newPassword } }),
  storage: () => request('/files/storage'),
  uploadAvatar: (formData) => request('/auth/avatar', { method: 'POST', body: formData }),
  deleteAvatar: () => request('/auth/avatar', { method: 'DELETE' }),

  // --- files ---
  byType: (type, limit = 200) =>
    request(`/files/by-type?type=${encodeURIComponent(type)}&limit=${limit}`),
  list: (parentId, orderBy, direction) => {
    const q = new URLSearchParams()
    if (parentId != null) q.set('parentId', parentId)
    if (orderBy) q.set('orderBy', orderBy)
    if (direction) q.set('direction', direction)
    const s = q.toString()
    return request('/files' + (s ? '?' + s : ''))
  },
  search: (kw) => request('/files/search?q=' + encodeURIComponent(kw)),
  node: (id) => request(`/files/${id}`),
  mkdir: (parentId, name) => request('/files/mkdir', { method: 'POST', body: { parentId, name } }),
  rename: (id, name) => request(`/files/${id}/rename`, { method: 'PATCH', body: { name } }),
  move: (id, targetParentId) =>
    request(`/files/${id}/move`, { method: 'POST', body: { targetParentId } }),
  /** 设置/取消公开（游客可见）。只有归属者或管理员能改 */
  setVisibility: (id, isPublic) =>
    request(`/files/${id}/visibility`, { method: 'PATCH', body: { isPublic } }),
  trash: (id) => request(`/files/${id}`, { method: 'DELETE' }),
  restore: (id) => request(`/files/${id}/restore`, { method: 'POST' }),
  // 回收站里进入某个已删文件夹看子项（回收站列表只列顶层，这是进去的入口）
  trashChildren: (id) => request(`/files/trash/${id}/children`),
  // 只恢复选中的这一条；父目录若还在回收站会被自动重建
  restoreOne: (id) => request(`/files/trash/${id}/restore-one`, { method: 'POST' }),
  purge: (id) => request(`/files/${id}/purge`, { method: 'DELETE' }),
  /** 清空回收站。返回 { purgedEntries, blobsReleased, freedBytes } */
  emptyTrash: () => request('/files/trash', { method: 'DELETE' }),
  trashList: () => request('/files/trash'),
  trashSummary: () => request('/files/trash/summary'),

  /** 小文件直传。
   *  parentId 为空时**不要拼进 URL** —— 拼成 `parentId=null` 会被后端当字符串
   *  解析成 Long 而报 NumberFormatException（表面是 500）。省略即落根目录。 */
  uploadSmall: (parentId, file) => {
    const fd = new FormData();
    fd.append('file', file);
    const q = parentId != null ? `?parentId=${parentId}` : '';
    return request(`/files/upload${q}`, { method: 'POST', body: fd });
  },

  // --- 分片上传 ---
  createUpload: (parentId, name, totalSize, chunkSize) =>
    request('/upload', { method: 'POST', body: { parentId, name, totalSize, chunkSize } }),
  uploadStatus: (id) => request(`/upload/${id}/status`),
  putChunk: (id, idx, blob) => {
    const fd = new FormData();
    fd.append('chunk', blob);
    return request(`/upload/${id}/${idx}`, { method: 'PUT', body: fd });
  },
  completeUpload: (id) => request(`/upload/${id}/complete`, { method: 'POST' }),
  abortUpload: (id) => request(`/upload/${id}`, { method: 'DELETE' }),

  // --- 分享 ---
  createShare: (nodeId, password, expireHours, maxDownloads) =>
    request('/shares', { method: 'POST', body: { nodeId, password, expireHours, maxDownloads } }),
  myShares: () => request('/shares'),
  revokeShare: (id) => request(`/shares/${id}`, { method: 'DELETE' }),
  saveShare: (id, password, targetParentId) =>
    request(`/shares/${id}/save`, { method: 'POST', body: { password, targetParentId } }),

  // --- 历史版本 ---
  listVersions: (nodeId) => request(`/files/${nodeId}/versions`),
  restoreVersion: (nodeId, versionId) =>
    request(`/files/${nodeId}/versions/${versionId}/restore`, { method: 'POST' }),

  /** 打包下载：返回原始 Response，调用方拿 blob() 再触发保存 */
  zipFiles: (ids, name) =>
    request('/files/zip', { method: 'POST', body: { ids, name }, raw: true }),

  docTree: (rootId) => request('/docs/tree' + (rootId ? '?rootId=' + rootId : '')),

  // --- 账号与设置（AccountController） ---
  accountProfile: () => request('/account/profile'),
  updateAccountProfile: (body) =>
    request('/account/profile', { method: 'PUT', body }),

  securityQuestions: () => request('/account/security-questions'),
  setSecurityQuestions: (items) =>
    request('/account/security-questions', { method: 'PUT', body: items }),

  devices: () => request('/account/devices'),
  revokeOtherDevices: () => request('/account/devices/revoke-others', { method: 'POST' }),
  revokeDevice: (id) => request(`/account/devices/${id}`, { method: 'DELETE' }),

  // --- 用户管理（管理员 / 超管） ---
  listUsers: (keyword) =>
    request('/account/users' + (keyword ? `?keyword=${encodeURIComponent(keyword)}` : '')),
  changeUserRole: (id, role) =>
    request(`/account/users/${id}/role`, { method: 'PUT', body: { role } }),
  setUserStatus: (id, status) =>
    request(`/account/users/${id}/status`, { method: 'PUT', body: { status } }),
  setUserQuota: (id, quota) =>
    request(`/account/users/${id}/quota`, { method: 'PUT', body: { quota } }),
  /** 下载限速（KB/s）。kbps 传 0 或 null = 不限速 */
  setUserDownloadLimit: (id, kbps) =>
    request(`/account/users/${id}/download-limit`, { method: 'PUT', body: { kbps } }),

  // --- 下载记录 / 收藏（右侧栏） ---
  downloads: (limit = 20) => request(`/me/downloads?limit=${limit}`),
  clearDownloads: () => request('/me/downloads', { method: 'DELETE' }),
  deleteDownload: (id) => request(`/me/downloads/${id}`, { method: 'DELETE' }),

  stars: (limit = 30) => request(`/me/stars?limit=${limit}`),
  star: (nodeId) => request(`/me/star/${nodeId}`, { method: 'POST' }),
  unstar: (nodeId) => request(`/me/star/${nodeId}`, { method: 'DELETE' }),
  /** 一次问「这些文件里我收藏了哪些」，避免列表每行发一个请求 */
  starredIn: (ids) => request('/me/stars/in', { method: 'POST', body: { ids } }),

  // --- 忘记密码（未登录，三步） ---
  forgotQuestions: (email) =>
    request('/auth/forgot/questions', { method: 'POST', body: { email } }),
  forgotVerify: (email, answers) =>
    request('/auth/forgot/verify', { method: 'POST', body: { email, answers } }),
  forgotReset: (ticket, password) =>
    request('/auth/forgot/reset', { method: 'POST', body: { ticket, password } }),

  // --- 节点权限（管理员） ---
  // 看某节点上显式写了哪些规则（不含继承来的）
  nodeAcl: (nodeId) => request(`/admin/nodes/${nodeId}/acl`),
  // 设「所有人」的默认权限。传 null 表示删掉这条规则
  setNodeAclEveryone: (nodeId, perm) =>
    request(`/admin/nodes/${nodeId}/acl`, {
      method: 'PUT',
      body: perm ? { everyone: perm } : { everyone: null, userId: null },
    }),
  // 给某个人单独设权限（就近覆盖「所有人」）
  setNodeAclUser: (nodeId, userId, perm) =>
    request(`/admin/nodes/${nodeId}/acl`, {
      method: 'PUT', body: { userId, perm },
    }),
  delNodeAclUser: (nodeId, userId) =>
    request(`/admin/nodes/${nodeId}/acl/${userId}`, { method: 'DELETE' }),
  // 问「我对这个节点有什么权限」，前端据此决定按钮显不显示
  myPerm: (nodeId) => request(`/admin/nodes/${nodeId}/my-perm`),

  // --- 注册白名单（管理员） ---
  // 网盘不开放注册，这里列出谁有注册权
  listWhitelist: () => request('/admin/register-whitelist'),
  addWhitelist: ({ pattern, kind, note }) =>
    request('/admin/register-whitelist', { method: 'POST', body: { pattern, kind, note } }),
  delWhitelist: (id) => request(`/admin/register-whitelist/${id}`, { method: 'DELETE' }),
  checkWhitelist: (email) =>
    request(`/admin/register-whitelist/check?email=${encodeURIComponent(email)}`),
};

export function downloadUrl(id) {
  return `${BASE}/files/${id}/download?access_token=${encodeURIComponent(token)}`;
}

export function previewUrl(id) {
  return `${BASE}/files/${id}/preview?access_token=${encodeURIComponent(token)}`;
}

/** 缩略图地址。必须带 access_token —— <img src> 发不出 Authorization 头。
 *  没有缩略图时后端回 404，前端 onerror 回退到 emoji 图标。 */
export function thumbUrl(id) {
  return `${BASE}/files/${id}/thumb?access_token=${encodeURIComponent(token)}`;
}

/** 复制到目标目录。普通用户也有这个权限（破坏性操作才归管理员）。 */
export function copyFile(id, targetParentId) {
  return request(`/files/${id}/copy`, { method: 'POST', body: { targetParentId: targetParentId ?? null } });
}

/** 操作记录（管理员）。默认最近 30 天。 */
export function auditList(days = 30) {
  return request(`/admin/audit?days=${days}`);
}

/** 撤回一条操作。 */
export function auditUndo(id) {
  return request(`/admin/audit/${id}/undo`, { method: 'POST' });
}

/** 解压 zip 到同目录。返回新建文件夹 id。 */
export function unzipFile(id) {
  return request(`/files/${id}/unzip`, { method: 'POST' });
}

/** 文件详情（路径 / sha256 / 引用数 / 时间）。 */
export function fileDetail(id) {
  return request(`/files/${id}/detail`);
}

export { ApiError };