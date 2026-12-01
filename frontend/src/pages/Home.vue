<template>
  <div class="page home-page">

    <!-- 主区内容。外层的 shell/side/main 由 AppShell 提供，
             这里不要再套 <main>，否则会出现两层 main、padding 叠一次。

             右键挂在整块 .content 上，而不是只挂 .list：
             空文件夹 / 空回收站渲染的是 .empty 空态块，不是 .list，
             右键落在那里会一路冒泡到 body，弹出的是浏览器原生菜单。
             挂在这里之后，行内右键仍然优先（.row 自己有 .prevent.stop）。 -->
        <div class="content" :class="{ 'intro-main': entering }"
             @contextmenu.prevent="openCtx(null, $event)">
      <!-- 框选矩形：position: fixed，画在视口坐标里，pointer-events 关掉免得挡住 hit-test -->
      <div v-if="marquee" class="marquee" :style="marqueeStyle"></div>
      <header class="topbar">
        <div class="crumbs">
          <template v-if="view === 'files'">
            <span class="crumb" :class="{ cur: trail.length === 0, 'crumb-drop': dropCrumbId === 0 }"
                  @click="goHome" @dragover.prevent="onCrumbOver(0)" @dragleave="onCrumbLeave(0)"
                  @drop.prevent.stop="onCrumbDrop(0)">我的文件</span>
          <template v-if="typeView">
            <span class="sep">/</span>
            <span class="crumb cur">{{ typeLabel }}</span>
          </template>
            <template v-for="(c, i) in trail" :key="c.id">
              <span class="sep">/</span>
              <span class="crumb" :class="{ cur: i === trail.length - 1, 'crumb-drop': dropCrumbId === c.id }"
                    @click="jumpTo(i)" @dragover.prevent="onCrumbOver(c.id)"
                    @dragleave="onCrumbLeave(c.id)" @drop.prevent.stop="onCrumbDrop(c.id)">{{ c.name }}</span>
            </template>
          </template>
          <template v-else-if="view === 'trash'">
            <span class="crumb" :class="{ cur: trashTrail.length === 0 }"
                  @click="trashUp">回收站</span>
            <template v-for="(c, i) in trashTrail" :key="c.id">
              <span class="sep">/</span>
              <span class="crumb" :class="{ cur: i === trashTrail.length - 1 }"
                    @click="trashBackTo(i)">{{ c.name }}</span>
            </template>
          </template>
        </div>

        <div class="top-actions">
                  <button class="icon-btn" title="刷新" @click="refresh">↻</button>

                  <!-- 新建：圆角方框 + 粗十字，点开才展开具体动作 -->
                  <div class="new-wrap">
                    <button class="new-fab" :class="{ open: newMenu }" title="新建"
                            @click.stop="newMenu = !newMenu">
                      <svg viewBox="0 0 24 24" aria-hidden="true">
                        <path d="M12 5.2v13.6M5.2 12h13.6" />
                      </svg>
                    </button>
                    <transition name="new-pop">
                      <!-- 注意：这里不能写 @click.stop，它会截住子项的点击，菜单项永远收不到 click。
                         要挡住的是"点菜单内部别关菜单"，交给 closeMenu 里判断 .new-wrap 即可。 -->
                      <div v-if="newMenu" class="new-menu">
                        <div class="new-item" @click="newAction('upload-files')">
                          <i class="ni-ic">📄</i><span>上传文件</span>
                        </div>
                        <div class="new-item" @click="newAction('upload-folder')">
                          <i class="ni-ic">📁</i><span>上传文件夹</span>
                        </div>
                        <div class="new-sep"></div>
                        <div class="new-item" @click="newAction('mkdir')">
                          <i class="ni-ic">🗂</i><span>新建文件夹</span>
                        </div>
                        <div class="new-item" @click="newAction('readme')">
                          <i class="ni-ic">📝</i><span>新建 README</span>
                        </div>
                      </div>
                    </transition>
                  </div>
                </div>
              </header>

      <div class="bar-info">
        <span class="muted">
          <template v-if="searching">搜索「{{ searchKw }}」命中 {{ items.length }} 项</template>
          <template v-else-if="view === 'trash'">
            回收站 {{ items.length }} 项
            <span class="trash-note">· 保留 {{ trashDays }} 天，过期自动清除</span>
          </template>
          <template v-else>{{ items.length }} 项</template>
        </span>
        <div class="right-side">
          <button v-if="view === 'trash' && items.length > 0" class="btn btn-sm btn-danger"
                  @click="emptyTrash">清空回收站</button>
          <button v-if="searching" class="btn btn-sm" @click="clearSearch">返回目录</button>
        </div>
      </div>

      <!-- 分类视图（图片/视频/音乐/压缩包）不再另起一套卡片墙：
           花蝉 2026-12-01 说「应该大体表现的和『我的文件』一样」，
           所以它直接复用下面那张表，只是数据源换成 /files/by-type，
           并多一列「所在目录」——同一个组件同一套交互，才不会两边手感不一样。 -->
      <div v-if="loading" class="empty-plain">加载中…</div>

      <div v-else-if="items.length === 0" class="empty">
        <div class="empty-icon">{{ view === 'trash' ? '🗑' : '📂' }}</div>
        <p v-if="view === 'trash'">回收站是空的</p>
        <p v-else-if="searching">没有匹配的文件</p>
        <p v-else-if="typeView">「{{ typeLabel }}」里还没有文件</p>
        <p v-else>这里还空着，上传文件或新建文件夹</p>
      </div>

      <div v-else class="list" :class="{ 'trash-view': view === 'trash' }"
           ref="listEl" @mousedown="onListMouseDown" @click.self="onListBlankClick"
           @contextmenu.self.prevent="openCtx(null, $event)">
        <!-- 批量操作条：只在有选中时出现，不占常态空间。
             钉在列表上方（sticky），滚动列表时它跟着走 —— 勾了一屏文件后
             要执行「打包下载」，按钮不该被滚到看不见的地方。 -->
        <transition name="pickbar">
          <div v-if="picked.size > 0" class="pick-bar">
            <span class="pick-count">已选 <b>{{ picked.size }}</b> 项</span>
            <span class="pick-sep"></span>
            <button class="pick-btn" @click="togglePickAll">
              {{ allPicked ? '取消全选' : '全选本页' }}
            </button>
            <button class="pick-btn" @click="clearPick">取消选择</button>
            <span class="pick-spacer"></span>
            <button v-if="view !== 'trash'" class="pick-btn" @click="pickDownloadZip">打包下载</button>
            <button v-if="view !== 'trash'" class="pick-btn" @click="pickSendToDownloader">发送到下载器</button>
            <button v-if="view === 'trash'" class="pick-btn danger" @click="pickPurge">彻底删除</button>
            <button v-else-if="isAdmin" class="pick-btn danger" @click="pickRemove">移入回收站</button>
          </div>
        </transition>
        <div class="thead">
          <!-- 全选。三态语义（全未选 / 部分选 / 全选）用一个原生 indeterminate 表达，
               比画三套图标省事，而且屏幕阅读器也认。 -->
          <div class="th th-pick">
            <input type="checkbox" class="pick-box" :checked="allPicked" :indeterminate.prop="somePicked"
                   :disabled="!pickableItems.length"
                   :title="allPicked ? '取消全选' : '全选'"
                   @change="togglePickAll" @click.stop />
          </div>
          <div class="th th-name-group" @click="setSort('name')">
            <span class="th-icon-inline"></span>
            <span>名称<i v-if="orderBy === 'name'">{{ dir === 'asc' ? '↑' : '↓' }}</i></span>
          </div>
          <div class="th th-path" v-if="searching || typeView">所在目录</div>
          <div class="th th-type" v-else>类型</div>
          <div class="th th-size" @click="setSort('size')">
            大小<i v-if="orderBy === 'size'">{{ dir === 'asc' ? '↑' : '↓' }}</i>
          </div>
          <div class="th th-time" @click="setSort('updatedAt')">
            {{ view === 'trash' ? '剩余保留' : '修改时间' }}<i v-if="orderBy === 'updatedAt'">{{ dir === 'asc' ? '↑' : '↓' }}</i>
          </div>
          <div class="th th-ops">操作</div>
        </div>
        <div v-for="it in items" :key="it.id" class="row" @click="onItemClick(it)"
             :data-node-id="it.id"
             :draggable="view !== 'trash' && isAdmin"
             :class="{ 'ctx-target': ctxMenu && ctxMenu.node && ctxMenu.node.id === it.id,
                       'row-enterable': view === 'trash' && it.kind === 'dir',
                       'row-picked': isPicked(it),
                       'row-dragging': dragIds.includes(it.id),
                       'drop-target': dropRowId === it.id }"
             @mousedown="onRowPressStart(it, $event)"
             @dragstart="onRowDragStart(it, $event)"
             @dragend="onRowDragEnd"
             @dragover="onRowDragOver(it, $event)"
             @dragleave="onRowDragLeave(it)"
             @drop="onRowDrop(it, $event)"
             @dblclick="view === 'trash' && it.kind === 'dir' && enterTrashDir(it)"
             @contextmenu.prevent.stop="openCtx(it, $event)">
          <div class="row-pick">
            <input type="checkbox" class="pick-box" :checked="isPicked(it)"
                   @click.stop @change="togglePick(it)" />
          </div>
          <div class="row-icon" :class="{ 'has-thumb': isImageName(it.name), 'is-dir': it.kind === 'dir' }">
            <img v-if="isImageName(it.name) && !thumbFailed[it.id]"
                 :src="thumbUrl(it.id)" :alt="it.name"
                 class="row-thumb" @error="thumbFailed[it.id] = true" />
            <!-- 文件夹用统一的「纸夹 + 印章」造型：颜色按内容分类，中间一个字说明这是什么。
                 比 emoji 稳（各平台字体不一样，📁 在 Windows 上又扁又灰），也不抢主题。 -->
            <svg v-else-if="it.kind === 'dir'" class="folder-ic" viewBox="0 0 40 34" aria-hidden="true">
              <path class="folder-back" d="M2 8a3 3 0 0 1 3-3h9l3.2 3H35a3 3 0 0 1 3 3v16a3 3 0 0 1-3 3H5a3 3 0 0 1-3-3V8z"
                    :style="{ fill: folderMeta(it.name).soft }" />
              <path class="folder-front" d="M2 13a3 3 0 0 1 3-3h30a3 3 0 0 1 3 3v14a3 3 0 0 1-3 3H5a3 3 0 0 1-3-3V13z"
                    :style="{ fill: folderMeta(it.name).tint }" />
              <text class="folder-seal" x="20" y="26" text-anchor="middle">{{ folderMeta(it.name).seal }}</text>
            </svg>
            <template v-else>{{ fileIcon(it.name) }}</template>
          </div>
          <div class="row-name" :title="it.name">{{ it.name }}</div>
          <div class="row-path muted" v-if="searching || typeView" :title="parentPathOf(it.path)">
            {{ parentPathOf(it.path) }}
          </div>
          <div class="row-type muted">{{ it.kind === 'dir' ? '文件夹' : extOf(it.name) }}</div>
          <div class="row-size muted">{{ it.kind === 'dir' ? '—' : sizeText(it.size) }}</div>
          <div class="row-time muted">
            <template v-if="view === 'trash'">
              <span :class="{ 'expiring': daysLeft(it) !== null && daysLeft(it) <= 3 }"
                    :title="'移入回收站时间：' + fmtDate(it.trashedAt)">
                {{ daysLeft(it) !== null ? daysLeft(it) + ' 天后清除' : fmtDate(it.updatedAt) }}
              </span>
            </template>
            <template v-else>{{ fmtDate(it.updatedAt) }}</template>
          </div>
          <div class="row-ops" @click.stop>
            <template v-if="view === 'trash'">
              <!-- 在回收站里进了某个已删文件夹，恢复按钮走「单条恢复」：
                   只把这一个救回去，其余兄弟留在原地。最外层仍然用「恢复」（整包）。 -->
              <button v-if="trashTrail.length > 0 && it.kind === 'dir'"
                      class="btn btn-sm" @click="enterTrashDir(it)">进入</button>
              <button v-if="trashTrail.length > 0" class="btn btn-sm" @click="restoreOne(it)">恢复此项</button>
              <button v-else-if="it.kind === 'dir'" class="btn btn-sm" @click="enterTrashDir(it)">查看</button>
              <button v-if="trashTrail.length === 0" class="btn btn-sm" @click="restore(it)">恢复</button>
              <button class="btn btn-sm btn-danger" @click="purge(it)">彻底删除</button>
            </template>
            <template v-else>
              <button v-if="it.kind === 'file' && canPreview(it)" class="btn btn-sm" @click="preview(it)">预览</button>
              <button v-if="it.kind === 'file'" class="btn btn-sm" @click="download(it)">下载</button>
              <!-- 目录不能单个「下载」，但可以整体打包下载 -->
              <button v-if="it.kind === 'dir'" class="btn btn-sm" @click="downloadZip([it], it.name)">打包下载</button>
              <button class="btn btn-sm" @click="share(it)">分享</button>
              <!-- 收藏（星标）。实心=已收藏。放在操作区而不是只藏在右键菜单里，
                   因为「标一下」是很轻的动作，藏进二级菜单没人会用。 -->
              <button class="btn btn-sm icon-only star-btn" :class="{ on: isStarred(it.id) }"
                      :title="isStarred(it.id) ? '取消收藏' : '收藏'"
                      @click.stop="toggleStar(it)">
                <svg viewBox="0 0 24 24"><path d="M12 4l2.5 5.2 5.7.8-4.1 4 1 5.7-5.1-2.7-5.1 2.7 1-5.7-4.1-4 5.7-.8z" /></svg>
              </button>
              <div class="more-wrap">
                <button class="btn btn-sm icon-only" @click.stop="toggleMenu(it)">⋯</button>
                <div v-if="menuFor === it.id" class="menu" @click.stop>
                  <div v-if="it.kind === 'file' && canPreview(it)" class="menu-item"
                       @click="preview(it)">在线预览</div>
                  <div v-if="it.kind === 'file'" class="menu-item"
                       @click="sendToDownloader([it])">用下载器下载</div>
                  <div v-if="it.kind === 'file'" class="menu-item" @click="openVersions(it)">历史版本…</div>
                  <div class="menu-item" @click="showDetail(it)">详情</div>
                  <div v-if="it.name.toLowerCase().endsWith('.zip')" class="menu-item"
                       @click="unzipNode(it)">解压到这里</div>
                  <div class="menu-item" @click="copyNode(it)">复制</div>
                  <div v-if="clip && it.kind === 'dir'" class="menu-item" @click="pasteInto(it)">粘贴到这里</div>
                  <div v-if="isAdmin" class="menu-item" @click="doRename(it)">重命名</div>
                  <div v-if="isAdmin" class="menu-item" @click="openMove(it)">移动到…</div>
                  <div class="menu-item" @click="downloadZip([it], it.name)">{{ it.kind === 'dir' ? '打包下载' : '下载' }}</div>
                  <div class="menu-item" @click="togglePublic(it)">{{ it.isPublic ? '取消公开' : '设为公开' }}</div>
                  <template v-if="isAdmin">
                    <div class="menu-sep"></div>
                    <div class="menu-item" @click="openAcl(it)">权限设置…</div>
                  </template>
                  <template v-if="isAdmin">
                    <div class="menu-sep"></div>
                    <div class="menu-item danger" @click="remove(it)">移入回收站</div>
                  </template>
                </div>
              </div>
            </template>
          </div>
        </div>
      </div>

      <!-- 底部状态栏：桌面端网盘的标配。夸克/资源管理器都有这一条，
           选了一屏文件之后「选了几个、多大」得能一眼看到，不用自己数。 -->
      <div v-if="view !== 'trash' && !typeView && items.length" class="status-bar">
        <span class="sb-item">共 {{ items.length }} 项</span>
        <span v-if="picked.size" class="sb-item sb-sel">
          已选 {{ picked.size }} 项<template v-if="pickedSizeText"> · {{ pickedSizeText }}</template>
        </span>
        <span class="sb-spacer"></span>
        <span class="sb-tip muted">空白处拖动可框选</span>
      </div>

      <div v-if="uploads.length" class="uploads">
        <div class="up-title">上传队列 <span class="muted">{{ uploads.length }}</span></div>
        <div v-for="u in uploads" :key="u.key" class="up-row">
          <div class="up-name" :title="u.name">{{ u.name }}</div>
          <div class="up-bar"><div class="up-in" :class="{ err: u.pct < 0 }"
                                  :style="{ width: Math.max(u.pct, 0) + '%' }"></div></div>
          <div class="up-pct">{{ u.pct < 0 ? '失败' : u.pct + '%' }}</div>
        </div>
      </div>
    </div>

    

    <input ref="fileInput" type="file" multiple hidden @change="onPick" />
    <input ref="folderInput" type="file" webkitdirectory directory multiple hidden @change="onPick" />

    <!-- 右键菜单：定位到鼠标处，超出视口自动翻转 -->
    <div v-if="ctxMenu" ref="ctxEl" class="ctx-menu" :style="ctxStyle" @click.stop>
      <!-- 右键点在某个条目上：ctxMenu.node 有值 -->
      <template v-if="ctxMenu.node">
        <template v-if="view === 'trash'">
          <div v-if="trashTrail.length > 0 && ctxMenu.node.kind === 'dir'" class="ctx-item"
               @click="ctxDo(enterTrashDir)">进入</div>
          <div v-else-if="trashTrail.length === 0 && ctxMenu.node.kind === 'dir'" class="ctx-item"
               @click="ctxDo(enterTrashDir)">查看里面的内容</div>
          <!-- 进了某个已删文件夹之后，恢复就是「只恢复这一条」；
               最外层仍然是整包恢复（点文件夹 = 整个文件夹回来）。 -->
          <div v-if="trashTrail.length > 0" class="ctx-item" @click="ctxDo(restoreOne)">恢复此项</div>
          <div v-else class="ctx-item" @click="ctxDo(restore)">恢复</div>
          <div class="ctx-sep"></div>
          <div class="ctx-item danger" @click="ctxDo(purge)">彻底删除</div>
        </template>
        <template v-else>
          <div v-if="ctxMenu.node.kind === 'dir'" class="ctx-item"
               @click="ctxDo(enterDir)">打开</div>
          <template v-else>
            <div v-if="canPreview(ctxMenu.node)" class="ctx-item" @click="ctxDo(preview)">在线预览</div>
            <div class="ctx-item" @click="ctxDo(download)">下载</div>
            <div class="ctx-item" @click="ctxDo(sendToDownloader)">用下载器下载</div>
          </template>
          <div class="ctx-item" @click="ctxDo(share)">分享…</div>
          <div class="ctx-sep"></div>
          <div class="ctx-item" @click="ctxDo(showDetail)">详情</div>
          <div v-if="ctxMenu.node.name.toLowerCase().endsWith('.zip')" class="ctx-item"
               @click="ctxDo(unzipNode)">解压到这里</div>
          <div class="ctx-item" @click="ctxDo(copyNode)">复制</div>
          <div v-if="clip && ctxMenu.node.kind === 'dir'" class="ctx-item"
               @click="ctxDo(pasteInto)">粘贴到这里</div>
          <div v-if="isAdmin" class="ctx-item" @click="ctxDo(doRename)">重命名</div>
          <div v-if="isAdmin" class="ctx-item" @click="ctxDo(openMove)">移动到…</div>
          <div class="ctx-item" @click="ctxDo(togglePublic)">{{ ctxMenu.node.isPublic ? '取消公开' : '设为公开' }}</div>
          <div class="ctx-sep"></div>
          <!-- 打包下载只对目录给：单文件上方已经有「下载」，再来一条同名的
               等于同一件事问两遍（zip 包单个文件也没意义）。 -->
          <template v-if="ctxMenu.node.kind === 'dir'">
            <div class="ctx-item" @click="downloadZip([ctxMenu.node], ctxMenu.node.name)">打包下载</div>
            <div class="ctx-sep"></div>
          </template>
          <div v-if="isAdmin" class="ctx-item danger" @click="ctxDo(remove)">移入回收站</div>
        </template>
      </template>

      <!-- 空白处右键 -->
      <template v-else>
        <div class="ctx-item" @click="ctxDo(() => fileInput.click())">上传文件</div>
        <div class="ctx-item" @click="ctxDo(() => folderInput.click())">上传文件夹</div>
        <div class="ctx-item" @click="ctxDo(newFolder)">新建文件夹</div>
        <div class="ctx-sep"></div>
        <div class="ctx-item" @click="ctxDo(refresh)">刷新</div>
      </template>
      <div class="ctx-sep"></div>
      <div class="ctx-item" @click="ctxMenu = null">取消</div>
    </div>

    <!-- 轻提示：替代原生 alert（原生会阻塞页面） -->
    <transition name="toast">
      <div v-if="toast" class="toast" :class="toast.kind">{{ toast.text }}</div>
    </transition>

    <!-- 通用输入框（替代原生 prompt）：改名 / 新建文件夹共用 -->
    <div v-if="promptBox" class="mask" @click.self="closePrompt">
      <div class="modal modal-sm">
        <h3>{{ promptBox.title }}</h3>
        <p v-if="promptBox.hint" class="muted tip-line">{{ promptBox.hint }}</p>
        <input ref="promptInput" class="input" type="text" v-model="promptBox.value"
               :placeholder="promptBox.placeholder"
               @keydown.enter.prevent="doPrompt"
               @keydown.esc.prevent="closePrompt" />
        <p v-if="promptBox.err" class="err-line">{{ promptBox.err }}</p>
        <div class="modal-foot">
          <button class="btn" @click="closePrompt">取消</button>
          <button class="btn btn-primary" :disabled="promptBox.busy" @click="doPrompt">
            {{ promptBox.busy ? '处理中…' : promptBox.okText }}
          </button>
        </div>
      </div>
    </div>

    <!-- 通用确认框（替代原生 confirm） -->
    <div v-if="confirmBox" class="mask" @click.self="confirmBox = null">
      <div class="modal modal-sm">
        <h3>{{ confirmBox.title }}</h3>
        <p class="tip-line">{{ confirmBox.text }}</p>
        <div class="modal-foot">
          <button class="btn" @click="confirmBox = null">取消</button>
          <button class="btn" :class="confirmBox.danger ? 'btn-danger' : 'btn-primary'"
                  @click="runConfirm">{{ confirmBox.okText }}</button>
        </div>
      </div>
    </div>

    <div v-if="shareBox" class="mask" @click.self="shareBox = null">
      <div class="modal">
        <h3>分享「{{ shareBox.node.name }}」</h3>
        <label><span>提取码（留空则免密）</span>
          <input class="input" v-model="shareBox.password" placeholder="可选" />
        </label>
        <label><span>有效期（小时，留空永久）</span>
          <input class="input" v-model.number="shareBox.hours" type="number" placeholder="如 24" />
        </label>
        <div v-if="shareBox.result" class="share-out">
          <div class="link-row">
            <span class="link-tag">分享页</span>
            <input class="input" :value="shareBox.result.page" readonly @focus="$event.target.select()" />
            <button class="btn btn-sm" @click="copy(shareBox.result.page)">复制</button>
          </div>
          <div v-if="shareBox.result.direct" class="link-row">
            <span class="link-tag">直链</span>
            <input class="input" :value="shareBox.result.direct" readonly @focus="$event.target.select()" />
            <button class="btn btn-sm" @click="copy(shareBox.result.direct)">复制</button>
            <button class="btn btn-sm" @click="pushShareDirect">用下载器下载</button>
          </div>
          <div class="qr-row">
            <img v-if="shareBox.result.qr" class="qr-img" :src="shareBox.result.qr" alt="分享二维码" />
            <p class="muted tip tip-inline">
              分享页发给对方就能在浏览器里下载<span v-if="shareBox.result.direct">；直链可以直接粘进多线程下载器</span>。
            </p>
          </div>
          <p v-if="shareBox.result.direct && shareBox.password" class="muted tip warn-tip">
            这条直链里带着提取码明文，只发给可信的人。
          </p>
          <p v-if="!shareBox.result.direct" class="muted tip">
            分享的是文件夹，没有单文件直链 —— 对方打开分享页后自己挑。
          </p>
        </div>
        <div class="modal-foot">
          <button class="btn" @click="shareBox = null">关闭</button>
          <button v-if="!shareBox.result" class="btn btn-primary" @click="doShare">创建分享</button>
        </div>
      </div>
    </div>

    <!-- 历史版本 -->
    <div v-if="verBox" class="mask" @click.self="verBox = null">
      <div class="modal ver-modal">
        <h3>历史版本「{{ verBox.node.name }}」</h3>
        <p class="muted ver-tip">
          在同一个位置再传一次同名文件，旧内容会留在这里。回退时当前内容也会自动存一份，所以回退本身也能反悔。
        </p>
        <div v-if="verBox.loading" class="ver-empty">读取中…</div>
        <div v-else-if="!verBox.items.length" class="ver-empty">
          还没有历史版本
          <div class="muted ver-empty-sub">上传一版同名文件后，旧内容就会出现在这里。</div>
        </div>
        <div v-else class="ver-list">
          <div v-for="v in verBox.items" :key="v.id" class="ver-item" :class="{ cur: v.current }">
            <div class="ver-row1">
              <span class="ver-when">{{ fmtDate(v.savedAt) }}</span>
              <span v-if="v.current" class="ver-cur">当前内容</span>
            </div>
            <div class="ver-meta">
              {{ sizeText(v.size) }}<template v-if="v.savedByName"> · {{ v.savedByName }}</template>
              <template v-if="v.note"> · {{ v.note }}</template>
            </div>
            <button class="btn btn-sm" :disabled="v.current || verBox.busy"
                    @click="doRestore(v)">{{ v.current ? '已是这一版' : '恢复到这一版' }}</button>
          </div>
        </div>
        <div class="modal-foot">
          <button class="btn" @click="verBox = null">关闭</button>
        </div>
      </div>
    </div>

    <!-- 移动对话框 -->
    <div v-if="moveBox" class="mask" @click.self="moveBox = null">
      <div class="modal">
        <h3>移动「{{ moveBox.node.name }}」</h3>
        <p class="muted move-tip">选择目标目录</p>
        <div class="dir-picker">
          <div class="dp-crumb">
            <span class="dp-link" @click="dpGo(null)">我的文件</span>
            <template v-for="(c, i) in moveBox.trail" :key="c.id">
              <span class="dp-sep">/</span>
              <span class="dp-link" @click="dpJump(i)">{{ c.name }}</span>
            </template>
          </div>
          <div class="dp-list">
            <div v-if="moveBox.dirs.length === 0" class="dp-empty muted">这个目录下没有子文件夹</div>
            <div v-for="d in moveBox.dirs" :key="d.id" class="dp-item"
                 :class="{ disabled: moveBox.node.kind === 'dir' && d.path.startsWith(moveBox.node.path + '/') }"
                 @click="dpEnter(d)">
              <span class="dp-ic">📁</span>
              <span class="dp-nm">{{ d.name }}</span>
              <span class="dp-arrow" v-if="!moveBox.node.path.startsWith(d.path + '/')">›</span>
            </div>
          </div>
        </div>
        <div class="modal-foot">
          <button class="btn" @click="moveBox = null">取消</button>
          <button class="btn btn-primary" @click="doMove">移动到这里</button>
        </div>
      </div>
    </div>

    <!-- 权限设置面板（仅管理员） -->
    <div v-if="aclNode" class="mask" @click.self="aclNode = null">
      <div class="modal">
        <h3>「{{ aclNode.name }}」的权限</h3>
        <p class="muted acl-tip">
          这里的设置只管这一层；子目录不单独设，就跟着这里走。
        </p>

        <div class="acl-sec">
          <div class="acl-sec-title">所有人</div>
          <div class="acl-grid">
            <label class="acl-chk">
              <input type="checkbox" v-model="aclEveryone.browse" /> 浏览
            </label>
            <label class="acl-chk">
              <input type="checkbox" v-model="aclEveryone.preview" /> 预览
            </label>
            <label class="acl-chk">
              <input type="checkbox" v-model="aclEveryone.download" /> 下载
            </label>
            <label class="acl-chk">
              <input type="checkbox" v-model="aclEveryone.upload" /> 上传
            </label>
          </div>
          <div class="acl-act">
            <button class="btn btn-sm btn-primary" :disabled="aclBusy" @click="saveAclEveryone">
              保存
            </button>
          </div>
        </div>

        <div class="acl-sec">
          <div class="acl-sec-title">单独指定某人</div>
          <div class="acl-row">
            <select class="input" v-model="aclForm.userId">
              <option value="">选择用户…</option>
              <option v-for="u in aclUsers" :key="u.id" :value="u.id">
                {{ u.nickname || u.email }}
              </option>
            </select>
          </div>
          <div class="acl-grid">
            <label class="acl-chk">
              <input type="checkbox" v-model="aclForm.browse" /> 浏览
            </label>
            <label class="acl-chk">
              <input type="checkbox" v-model="aclForm.preview" /> 预览
            </label>
            <label class="acl-chk">
              <input type="checkbox" v-model="aclForm.download" /> 下载
            </label>
            <label class="acl-chk">
              <input type="checkbox" v-model="aclForm.upload" /> 上传
            </label>
          </div>
          <div class="acl-act">
            <button class="btn btn-sm btn-primary" :disabled="aclBusy" @click="saveAclUser">
              保存
            </button>
          </div>
        </div>

        <div v-if="aclRows.length" class="acl-sec">
          <div class="acl-sec-title">已经有了的规则</div>
          <div v-for="r in aclRows" :key="r.id" class="acl-existing">
            <span class="acl-who">{{ r.userId === null ? '所有人' : (r.nickname || ('用户 ' + r.userId)) }}</span>
            <span class="acl-flags">
              <span :class="{ on: r.browse }">浏览</span>
              <span :class="{ on: r.preview }">预览</span>
              <span :class="{ on: r.download }">下载</span>
              <span :class="{ on: r.upload }">上传</span>
            </span>
            <button class="btn btn-sm icon-only" title="收回" @click="revokeAclUser(r)">✕</button>
          </div>
        </div>

        <div class="modal-foot">
          <button class="btn" @click="aclNode = null">关闭</button>
        </div>
      </div>
    </div>

    <!-- 预览弹窗 -->
    <div v-if="previewBox" class="mask darker" @click.self="previewBox = null">
      <div class="preview-modal">
        <div class="pv-head">
          <div class="pv-name" :title="previewBox.node.name">{{ previewBox.node.name }}</div>
          <div class="pv-actions">
            <button class="btn btn-sm" @click="download(previewBox.node)">下载</button>
            <button class="btn btn-sm" @click="sendToDownloader([previewBox.node])">用下载器下载</button>
            <button class="btn btn-sm" @click="previewBox = null">关闭</button>
          </div>
        </div>
        <div class="pv-body">
          <img v-if="previewBox.kind === 'image'" :src="previewBox.url" :alt="previewBox.node.name" />
          <video v-else-if="previewBox.kind === 'video'" :src="previewBox.url" controls autoplay></video>
          <audio v-else-if="previewBox.kind === 'audio'" :src="previewBox.url" controls></audio>
          <iframe v-else-if="previewBox.kind === 'pdf'" :src="previewBox.url"></iframe>
          <pre v-else-if="previewBox.kind === 'text'">{{ previewBox.text }}</pre>
          <div v-else class="pv-unsupported muted">这种文件不支持在线预览，请下载后查看</div>
        </div>
      </div>
    </div>
  </div>

    <!-- 文件详情 -->
    <div v-if="detailOf" class="dt-mask" @click.self="detailOf = null">
      <div class="dt-card">
        <div class="dt-head">
          <span class="dt-title">{{ detailOf.name }}</span>
          <button class="dt-x" @click="detailOf = null">×</button>
        </div>
        <p v-if="!detailData" class="dt-loading">读取中…</p>
        <p v-else-if="detailData.error" class="dt-err">{{ detailData.error }}</p>
        <dl v-else class="dt-list">
          <dt>路径</dt><dd>{{ detailData.path }}</dd>
          <dt>类型</dt><dd>{{ detailData.kind === 'dir' ? '文件夹' : (detailData.mime || '未知') }}</dd>
          <dt>大小</dt><dd>{{ fmtSize(detailData.size) }}</dd>
          <dt>SHA-256</dt><dd class="mono">{{ detailData.sha256 || '—' }}</dd>
          <dt>创建</dt><dd>{{ fmtTime(detailData.created_at) }}</dd>
          <dt>更新</dt><dd>{{ fmtTime(detailData.updated_at) }}</dd>
          <dt>共用同一份内容</dt><dd>{{ detailData.blob_refs || 1 }} 个文件</dd>
          <dt>历史版本</dt><dd>{{ detailData.versions || 0 }} 个</dd>
          <dt>分享</dt><dd>{{ detailData.shares || 0 }} 个</dd>
        </dl>
      </div>
    </div>
</template>

<script setup>
import { ref, computed, watch, onMounted, onUnmounted, nextTick } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { api, setToken, getToken, downloadUrl, previewUrl, thumbUrl } from '../api.js'
import { qrDataUrl, directLink } from '../lib/qr.js'
import { prepareAvatar } from '../lib/image.js'
import { isConfigured, pushTasks } from '../lib/downloader.js'

const router = useRouter()
const route = useRoute()
const CHUNK = 8 * 1024 * 1024

const me = ref(null)
// 当前用户角色。只有 SUPER_ADMIN/ADMIN 能看权限入口（模板里的 isAdmin）。
const role = ref('USER')
const isAdmin = computed(() => role.value === 'SUPER_ADMIN' || role.value === 'ADMIN')

// 复制/粘贴（2026-12-01）：只记 id 和名字，粘贴时让后端真复制一份。
// 用剪贴板而不是「剪切」是因为花蝉的口径里普通用户只该有复制，不该有移动。
const clip = ref(null)

// 详情面板（2026-12-01）：点一下就出，不做「打开新页面」
const detailOf = ref(null)
const detailData = ref(null)

async function showDetail(it) {
  ctxMenu.value = null
  detailOf.value = it
  detailData.value = null
  try {
    detailData.value = await api.fileDetail(it.id)
  } catch (e) {
    detailData.value = { error: e.message || '读不到详情' }
  }
}

async function unzipNode(it) {
  ctxMenu.value = null
  showToast('正在解压，稍等…')
  try {
    const r = await api.unzipFile(it.id)
    showToast(`解压完成：${r.files} 个文件${r.skipped ? `，跳过 ${r.skipped} 个` : ''}`)
    refresh()
  } catch (e) {
    showToast(e.message || '解压失败')
  }
}

function copyNode(it) {
  clip.value = { id: it.id, name: it.name, kind: it.kind }
  ctxMenu.value = null
  showToast(`已复制「${it.name}」，到目标文件夹里点「粘贴」`)
}

async function pasteInto(it) {
  if (!clip.value) return
  ctxMenu.value = null
  try {
    const r = await api.copyFile(clip.value.id, it.id)
    showToast(`已粘贴「${clip.value.name}」`)
    if (r && r.id) picked.value = new Set([r.id])
    refresh()
  } catch (e) {
    showToast(e.message || '粘贴失败')
  }
}

// 权限面板：aclNode 是被操作的那个节点，aclRows 是它上面已有的显式规则
const aclNode = ref(null)
const aclRows = ref([])
const aclBusy = ref(false)
const aclUsers = ref([])
const aclForm = ref({ userId: '', browse: false, preview: false, download: false, upload: false })
const aclEveryone = ref({ browse: true, preview: true, download: false, upload: false })
const items = ref([])
const loading = ref(false)
const view = ref('files')
/// 回收站保留天数。默认 30 只是占位，真正值由 /files/trash/summary 带回来 ——
/// 写死在前端的话，后端改配置后界面上的说法就和实际清理行为对不上了。
const trashDays = ref(30)
const currentId = ref(null)
const trail = ref([])
const rootId = ref(null)   // 「我的文件」那层的真实节点 id，拖拽要用
/// 回收站里「进去看」的路径。回收站列表只列顶层条目（删一个非空文件夹不该
/// 在列表里炸出一堆子项），但用户要能从里面单独救回东西，所以给一条能进去的路。
/// 和 files 视图的 trail 分开存：两者语义不同，混用会在切换视图时串味。
const trashTrail = ref([])

/* ---------------- 多选 ----------------
   为什么用 Map 存 id 而不是给节点打 selected 标记：
   列表会被刷新（上传完成、切目录、轮询）替换成新对象，标记在旧对象上就丢了。
   用 id 集合，刷新后还是同一批 id 就仍然选中——用户不会因为一次自动刷新
   发现自己勾的东西全没了。

   只存 id 不存对象，还有个好处：删除/移动之后不用清理集合，
   `pickableItems` 每次从当前 items 里现算，自然就对不上了。 */
const picked = ref(new Set())

const pickableItems = computed(() => items.value)
const allPicked = computed(() =>
  pickableItems.value.length > 0 && pickableItems.value.every(i => picked.value.has(i.id)))
const somePicked = computed(() =>
  picked.value.size > 0 && !allPicked.value)

function isPicked(it) { return picked.value.has(it.id) }

function togglePick(it) {
  const next = new Set(picked.value)
  if (next.has(it.id)) next.delete(it.id)
  else next.add(it.id)
  picked.value = next
}

/// 表头的三态开关：已经全选就清空，否则全选。
/// 不写「点一下反选」——半选状态下反选的结果没人猜得出来。
function togglePickAll() {
  picked.value = allPicked.value ? new Set() : new Set(pickableItems.value.map(i => i.id))
}

function clearPick() { picked.value = new Set() }

/* ---------- 拖曳移动（2026-12-01 花蝉要的基础功能） ----------
   行的 mousedown 有框选在监听，但那边第一句就是
   `if (e.target.closest('.row')) return`，所以在行上按下不会被抢走；
   这里用 HTML5 原生 drag 事件，不引依赖。
   拖的是「已勾选的那批」，没勾选就只拖按下的这一行。 */
const dragIds = ref([])
const dropRowId = ref(null)
const dropCrumbId = ref(null)

/* 长按：桌面上按住不动 450ms 就弹菜单（花蝉 2026-12-01 说「长按没反应」——
   他期望的是按住能出选项。真正拖拽仍要按住再移动，HTML5 的 drag 必须有位移才触发）。 */
let pressTimer = null
let pressAt = null
let pressNode = null
let suppressClick = false

function onRowPressStart(it, e) {
  if (e.button !== 0) return
  if (view.value === 'trash') return
  pressAt = { x: e.clientX, y: e.clientY }
  pressNode = it
  clearTimeout(pressTimer)
  pressTimer = setTimeout(() => {
    if (!pressAt) return
    suppressClick = true
    openCtx(pressNode, { clientX: pressAt.x, clientY: pressAt.y, preventDefault() {}, stopPropagation() {} })
    pressAt = null
  }, 450)
  const cancel = (ev) => {
    const moved = ev && ev.clientX != null && pressAt &&
      (Math.abs(ev.clientX - pressAt.x) > 6 || Math.abs(ev.clientY - pressAt.y) > 6)
    if (!ev || moved || ev.type === 'mouseup') {
      clearTimeout(pressTimer)
      pressAt = null
      document.removeEventListener('mousemove', cancel, true)
      document.removeEventListener('mouseup', cancel, true)
    }
  }
  document.addEventListener('mousemove', cancel, true)
  document.addEventListener('mouseup', cancel, true)
}

function onRowDragStart(it, e) {
  if (view.value === 'trash') { e.preventDefault(); return }
  const ids = (isPicked(it) && picked.value.size) ? [...picked.value] : [it.id]
  dragIds.value = ids
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'move'
    // 有些浏览器不给拖拽传自定义类型，text/plain 最稳
    e.dataTransfer.setData('text/plain', ids.join(','))
  }
  document.body.classList.add('dragging-files')
}

function onRowDragEnd() {
  clearTimeout(hoverTimer); hoverId = null
  dragIds.value = []
  dropRowId.value = null
  dropCrumbId.value = null
  document.body.classList.remove('dragging-files')
}

function canAcceptDrop(it) {
  if (!dragIds.value.length) return false
  if (it.kind !== 'dir') return false
  return !dragIds.value.includes(it.id)   // 自己拖到自己身上没意义
}

let hoverTimer = null
let hoverId = null

function onRowDragOver(it, e) {
  if (!canAcceptDrop(it)) return
  e.preventDefault()                       // 不 prevent 就没有 drop 事件
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'move'
  dropRowId.value = it.id
  // 悬停 1.5 秒自动进去，省得为放进深层目录先松手再重拖。
  // 只对文件夹且不是正在拖的那批生效。
  if (it.kind === 'dir' && hoverId !== it.id) {
    clearTimeout(hoverTimer)
    hoverId = it.id
    hoverTimer = setTimeout(() => {
      hoverId = null
      dropRowId.value = null
      openDir(it)
    }, 1500)
  }
}

function openDir(it) {
  clearPick()
  open(it)
}

function onRowDragLeave(it) {
  if (dropRowId.value === it.id) dropRowId.value = null
  if (hoverId === it.id) { clearTimeout(hoverTimer); hoverId = null }
}

function onRowDrop(it, e) {
  if (!canAcceptDrop(it)) return
  e.preventDefault()
  moveInto(it.id, it.name)
}

function onCrumbOver(id) {
  if (!dragIds.value.length) return
  dropCrumbId.value = id
}

function onCrumbLeave(id) {
  if (dropCrumbId.value === id) dropCrumbId.value = null
}

async function ensureRootId() {
  if (rootId.value != null) return rootId.value
  try {
    const d = await api.list(null, orderBy.value, dir.value)   // 列根目录，拿子项的 parentId
    if (d.items && d.items.length) rootId.value = d.items[0].parentId
  } catch (e) { /* 空盘等情况，就不给拖到根 */ }
  return rootId.value
}

async function onCrumbDrop(id) {
  if (!dragIds.value.length) return
  const target = id === 0 ? await ensureRootId() : id
  if (target == null) return
  moveInto(target, id === 0 ? '我的文件' : '上级目录')
}

/// 一次拖拽可能带多个节点，逐个调 /files/{id}/move；
/// 后端对「移进自己的子孙目录」会拒绝，那种失败要如实报，不能静默吞。
async function moveInto(targetId, label) {
  const ids = dragIds.value.slice()
  onRowDragEnd()
  if (!ids.length) return
  // 拖回自己所在的目录 = 什么都没变，不该报「已移动」也不该发请求
  if (String(targetId) === String(currentId.value) ||
      (currentId.value == null && String(targetId) === String(rootId.value))) {
    showToast('它已经在这个文件夹里了')
    return
  }
  let ok = 0
  let failed = 0
  for (const id of ids) {
    if (id === targetId) continue
    try { await api.move(id, targetId); ok++ } catch (e) { failed++ }
  }
  clearPick()
  await refresh()
  if (failed) showToast(`已移动 ${ok} 项，${failed} 项失败（不能移到它自己里面？）`, 'err')
  else showToast(`已移动 ${ok} 项到「${label}」`)
}

/* ---------------- 框选（拖矩形选文件） ----------------
   夸克 / 资源管理器那种：在列表空白处按下拖动，划过的行全选中。
   几个必须踩对的点：
   1) 起手必须在空白处。落在 .row 里就不接管 —— 否则想拖蓝一段文件名，
      结果变成选中一堆文件，两个需求打架。
   2) mousedown 里 preventDefault，拖动期间 body 加 user-select: none。
      不加的话浏览器会把整页文字选中，松手后页面上一片蓝。
   3) 矩形用 position: fixed 画在**视口坐标**里：行的 getBoundingClientRect()
      也是视口坐标，两边同一套坐标系，滚动偏移不用算。
   4) 选中结果 = 划过的行；按住 Ctrl/Shift 起手时在原有选中上叠加。
   5) 松手后浏览器还会补一个 click，落在某行上会把刚框中的那行 toggle 掉 ——
      用 mqMoved 标记吞掉这一次点击。 */
const listEl = ref(null)
const marquee = ref(null)        // { x, y, w, h }，视口坐标
let mqState = null
let mqMoved = false

const marqueeStyle = computed(() => {
  const m = marquee.value
  if (!m) return {}
  return { left: m.x + 'px', top: m.y + 'px', width: m.w + 'px', height: m.h + 'px' }
})

function onListMouseDown(e) {
  if (e.button !== 0 || view.value === 'trash') return
  if (e.target.closest('.row')) return
  if (e.target.closest('button, input, a, select, .pick-bar, .thead')) return
  mqState = {
    x0: e.clientX, y0: e.clientY,
    base: new Set(picked.value),
    additive: e.ctrlKey || e.metaKey || e.shiftKey,
  }
  mqMoved = false
  marquee.value = { x: e.clientX, y: e.clientY, w: 0, h: 0 }
  document.addEventListener('mousemove', onListMouseMove)
  document.addEventListener('mouseup', onListMouseUp)
  document.body.classList.add('mq-dragging')
  e.preventDefault()
}

function onListMouseMove(e) {
  if (!mqState) return
  const x1 = Math.min(mqState.x0, e.clientX)
  const y1 = Math.min(mqState.y0, e.clientY)
  const x2 = Math.max(mqState.x0, e.clientX)
  const y2 = Math.max(mqState.y0, e.clientY)
  if (Math.abs(e.clientX - mqState.x0) > 3 || Math.abs(e.clientY - mqState.y0) > 3) mqMoved = true
  marquee.value = { x: x1, y: y1, w: x2 - x1, h: y2 - y1 }

  const next = new Set(mqState.additive ? mqState.base : [])
  for (const el of (listEl.value ? listEl.value.querySelectorAll('.row') : [])) {
    const b = el.getBoundingClientRect()
    if (b.left < x2 && b.right > x1 && b.top < y2 && b.bottom > y1) {
      const id = Number(el.dataset.nodeId)
      if (!Number.isNaN(id)) next.add(id)
    }
  }
  picked.value = next
}

function onListMouseUp() {
  document.removeEventListener('mousemove', onListMouseMove)
  document.removeEventListener('mouseup', onListMouseUp)
  document.body.classList.remove('mq-dragging')
  marquee.value = null
  mqState = null
}

/// 点空白处 = 取消选择（资源管理器的默认预期）。
/// 框选松手后那一下 click 要放过，否则刚框中的会被清掉。
function onListBlankClick() {
  if (mqMoved) { mqMoved = false; return }
  if (picked.value.size) clearPick()
}


/// 当前选中的节点对象，按列表顺序返回（批量操作要按原顺序处理）
const pickedNodes = computed(() =>
  pickableItems.value.filter(i => picked.value.has(i.id)))

/// 文件夹造型：先按内容归类，没归上就用名字本身给一个稳定的配色。
/// 这台服务器现存的是二十多个整合包（脆骨症、方可梦、格雷科技、机械动力…），
/// 每个包要是都长一样，一眼分不出来 —— 所以没命中关键词的目录用「首字 + 稳定配色」，
/// 同一个名字永远同一个颜色，换设备换浏览器都不变。
const FOLDER_KINDS = [
  { re: /启动器|launcher/i,                        seal: '启', tint: '#3f5a86', soft: '#dfe6f2' },
  { re: /指南|教程|说明|文档|手册/i,               seal: '书', tint: '#a97b4f', soft: '#f2e6d6' },
  { re: /QQ|群|加入/i,                             seal: '群', tint: '#4f8f78', soft: '#d9ece4' },
  { re: /杂项|misc/i,                              seal: '杂', tint: '#7a8794', soft: '#e5e9ee' },
  { re: /共享/i,                                   seal: '享', tint: '#5f8f9a', soft: '#dceef0' },
  { re: /插件|mod|模组/i,                          seal: '模', tint: '#7d6bb0', soft: '#e6e0f6' },
  { re: /图片|图像|截图|相册/i,                    seal: '图', tint: '#c2708a', soft: '#f7e0e8' },
  { re: /视频|录像|影片/i,                         seal: '影', tint: '#b06a6a', soft: '#f6e0e0' },
  { re: /备份|存档|backup/i,                       seal: '备', tint: '#7a8794', soft: '#e5e9ee' },
]
// 十个一眼能分开的墨色调，饱和度都压过，不会跳出版面
const FOLDER_PALETTE = [
  ['#5b7fb9', '#dbe6f6'], ['#4f8f78', '#d9ece4'], ['#a97b4f', '#f2e6d6'],
  ['#7d6bb0', '#e6e0f6'], ['#c2708a', '#f7e0e8'], ['#b06a6a', '#f6e0e0'],
  ['#6f8fa8', '#e2ecf3'], ['#8a8f5a', '#eceee0'], ['#9a6ea0', '#f0e2f2'],
  ['#5f8f9a', '#dceef0'],
]
function colorOf(name) {
  let h = 0
  for (let i = 0; i < name.length; i++) h = (h * 31 + name.charCodeAt(i)) % 9973
  return FOLDER_PALETTE[h % FOLDER_PALETTE.length]
}
function folderMeta(name) {
  const n = String(name || '')
  const hit = FOLDER_KINDS.find(k => k.re.test(n))
  if (hit) return hit
  const [tint, soft] = colorOf(n)
  // 印章取名字里第一个汉字/字母，整合包名字大多能一眼认出是哪个包
  const m = n.match(/[\u4e00-\u9fa5A-Za-z0-9]/)
  return { seal: m ? m[0].toUpperCase() : '夹', tint, soft }
}

/// 已选文件的总大小（文件夹不计，因为列表里本来就不显示目录大小）
const pickedSizeText = computed(() => {
  const total = pickedNodes.value
    .filter(n => n.kind === 'file')
    .reduce((s, n) => s + (n.size || 0), 0)
  return total > 0 ? sizeText(total) : ''
})
const uploads = ref([])
// 右侧竖栏是否展开（默认收起：顶部头像、底部放大镜）
const railOpen = ref(false)

/* ---------- 收藏（星标）----------
 * 用 Set 而不是数组：每行的星标要判「在不在里面」，文件一屏几十行，
 * includes 线性找会有几十次小搜索，Set 是 O(1)。
 * 数据来源是后端批量问一次（/me/stars/in），不是每行发一个请求。 */
const starredIds = ref(new Set())

function isStarred(id) { return starredIds.value.has(id) }

async function loadStarred() {
  const ids = items.value.map(x => x.id)
  if (!ids.length) { starredIds.value = new Set(); return }
  try {
    const hit = await api.starredIn(ids)
    starredIds.value = new Set(hit)
  } catch (e) {
    starredIds.value = new Set()
  }
}

async function toggleStar(it) {
  const has = starredIds.value.has(it.id)
  // 先改本地再发请求：点星标要立刻有反馈，等接口回来再变色太钝。
  // 请求失败再回滚。
  const next = new Set(starredIds.value)
  if (has) next.delete(it.id); else next.add(it.id)
  starredIds.value = next
  try {
    if (has) await api.unstar(it.id)
    else await api.star(it.id)
    // 侧栏的「收藏夹」是另一个组件实例，它自己不会知道这里改了。
    // 用事件通知它重拉 —— 否则用户收藏完展开右栏，看不到刚标的那条。
    window.dispatchEvent(new CustomEvent('drive:stars-changed'))
  } catch (e) {
    // 回滚到点之前的样子
    const back = new Set(starredIds.value)
    if (has) back.add(it.id); else back.delete(it.id)
    starredIds.value = back
  }
}

/// 内容层的身份标识：变了才播过渡。
/// 「我的文件」内部切目录也算一次内容变化（列表整块换掉），
/// 所以把 currentId 拼进来；回收站单独一个 key。
const contentKey = computed(() => {
  if (view.value === 'trash') return 'trash'
  return 'files:' + (currentId.value ?? 'root')
})


// ===== 头像 =====
/// 头像地址带版本参数，换完立刻能看到新图（浏览器不会用旧缓存）
const avatarUrl = ref(null)
const avatarBusy = ref(false)
const avatarInput = ref(null)

function syncAvatarFromMe() {
  const key = me.value?.avatarKey
  if (!key) { avatarUrl.value = null; return }
  // 两个要点：
  //  1) v= 用 key（带时间戳），换图后 URL 变 → 浏览器不会拿旧缓存
  //  2) 必须带 access_token：<img src> 发不出 Authorization 头，
  //     不带 token 这个请求会被拦截器判 401，图直接裂。拦截器本来就认
  //     access_token 查询参数（文件预览/下载都靠它），这里沿用它。
  const t = encodeURIComponent(getToken())
  avatarUrl.value = `/api/v1/auth/avatar?v=${encodeURIComponent(key)}&access_token=${t}`
}

function pickAvatar() {
  if (avatarBusy.value) return
  avatarInput.value && avatarInput.value.click()
}

async function onAvatarPicked(e) {
  let file = e.target.files && e.target.files[0]
  // 选完立刻清空，否则同一个文件第二次选不会触发 change
  e.target.value = ''
  if (!file) return

  try {
    file = await prepareAvatar(file)   // 大图先缩到 512px 的 WebP，手机照片也能传
  } catch (err) {
    showToast(err?.message || '这张图片用不了', 'err')
    return
  }

  const fd = new FormData()
  fd.append('file', file)
  avatarBusy.value = true
  try {
    const r = await api.uploadAvatar(fd)
    if (me.value) me.value.avatarKey = r.avatarKey
    // 走统一函数拼 URL，避免这里忘了带 access_token
    syncAvatarFromMe()
    showToast('头像已更新')
  } catch (err) {
    showToast(err.message || '头像上传失败', 'err')
  } finally {
    avatarBusy.value = false
  }
}

function askRemoveAvatar() {
  if (!avatarUrl.value || avatarBusy.value) return
  // askConfirm 是回调式：把动作塞进 run，确认后才执行
  askConfirm({
    title: '删除头像',
    text: '删除当前头像？删除后显示姓名首字。',
    okText: '删除头像',
    danger: true,
    run: async () => {
      avatarBusy.value = true
      try {
        await api.deleteAvatar()
        avatarUrl.value = null
        if (me.value) me.value.avatarKey = null
        showToast('头像已删除')
      } finally {
        avatarBusy.value = false
      }
    }
  })
}
// 新建菜单是否打开
const newMenu = ref(false)
const folderInput = ref(null)
const railSearch = ref(null)
const shareBox = ref(null)
const verBox = ref(null)
const moveBox = ref(null)
const previewBox = ref(null)
const menuFor = ref(null)
// 右键菜单：ctxMenu = { node, x, y }，node 为空表示在空白处右键
const ctxMenu = ref(null)
const ctxEl = ref(null)
const ctxStyle = ref({})
// 首次进入主页时播一次入场动画；从其他页回来不重播（reduced-motion 时直接不播）
const entering = ref(false)
const SKIP_INTRO = (() => {
  try {
    return sessionStorage.getItem('drive_intro_played') === '1'
      || window.matchMedia('(prefers-reduced-motion: reduce)').matches
  } catch { return false }
})()
// 通用输入框：{ title, hint, value, placeholder, okText, busy, err, submit }
const promptBox = ref(null)
const promptInput = ref(null)
// 通用确认框：{ title, text, okText, danger, run }
const confirmBox = ref(null)
// 轻提示（替代 alert）
const toast = ref(null)
let toastTimer = 0
const fileInput = ref(null)

const keyword = ref('')
const searchKw = ref('')
const searching = ref(false)
const orderBy = ref('name')
const dir = ref('asc')
const sorts = [
  { key: 'name', label: '名称' },
  { key: 'size', label: '大小' },
  { key: 'updatedAt', label: '时间' },
]

const pct = computed(() => {
  const q = me.value?.storageQuota || 0
  if (!q) return '0.0'
  return ((me.value.storageUsed / q) * 100).toFixed(1)
})
const barPct = computed(() => {
  const p = (me.value?.storageUsed / me.value?.storageQuota) * 100 || 0
  return p > 0 ? Math.max(p, 1.2) : 0
})
const usedText = computed(() => sizeText(me.value?.storageUsed || 0))
const quotaText = computed(() => sizeText(me.value?.storageQuota || 0))

function sizeText(b) {
  if (!b) return '0 B'
  const u = ['B', 'KB', 'MB', 'GB', 'TB']
  let i = 0, n = b
  while (n >= 1024 && i < u.length - 1) { n /= 1024; i++ }
  return `${n.toFixed(n >= 100 || i === 0 ? 0 : 1)} ${u[i]}`
}
function extOf(name) {
  const i = name.lastIndexOf('.')
  if (i < 0) return '文件'
  return name.slice(i + 1).toUpperCase()
}
function fileIcon(name) {
  const e = (name.split('.').pop() || '').toLowerCase()
  if (['md', 'txt'].includes(e)) return '📄'
  if (['png', 'jpg', 'jpeg', 'gif', 'webp', 'svg'].includes(e)) return '🖼'
  if (['mp4', 'mkv', 'avi', 'mov'].includes(e)) return '🎬'
  if (['mp3', 'flac', 'wav', 'm4a'].includes(e)) return '🎵'
  if (['zip', 'rar', '7z', 'tar', 'gz'].includes(e)) return '📦'
  if (e === 'pdf') return '📕'
  return '📄'
}

/** 有缩略图的扩展名。svg 不算：ImageIO 不处理它，后端也不生成。 */
function isImageName(name) {
  const e = (name.split('.').pop() || '').toLowerCase()
  return ['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'tif', 'tiff'].includes(e)
}

/** 缩略图加载失败的节点 id → 记住并回退到 emoji。
 *  用响应式对象而不是数组：按 id 判断是 O(1)，列表长了也不会卡。 */
const thumbFailed = ref({})
function parentPathOf(p) {
  const i = p.lastIndexOf('/')
  return i <= 0 ? '/' : p.slice(0, i)
}
function fmtDate(iso) {
  if (!iso) return '—'
  const d = new Date(iso)
  const diff = (Date.now() - d.getTime()) / 1000
  if (diff < 60) return '刚刚'
  if (diff < 3600) return `${Math.floor(diff / 60)} 分钟前`
  if (diff < 86400) return `${Math.floor(diff / 3600)} 小时前`
  if (diff < 86400 * 30) return `${Math.floor(diff / 86400)} 天前`
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

async function loadMe() {
  try {
    me.value = await api.me()
    syncAvatarFromMe()
    // 角色不在 /me 里（UserView 只有基本档案），单独问一次账户信息。
    // 失败不致命：isAdmin 保持 false，权限入口就不显示，正好是安全方向。
    try {
      const prof = await api.accountProfile()
      role.value = (prof && prof.role) || 'USER'
    } catch (e) { role.value = 'USER' }
  } catch (e) { /* 401 交给路由守卫 */ }
}

/// 分类视图（图片/视频/音乐）：来自 ?type=xxx。
/// 夸克那种左侧分类不是一棵树，而是「我所有文件里属于这一类的」，所以它不看当前目录。
const typeView = computed(() => String(route.query.type || ''))
const TYPE_LABEL = { image: '图片', video: '视频', audio: '音乐', doc: '文档', archive: '压缩包' }
const TYPE_EMOJI = { image: '🖼️', video: '🎬', audio: '🎵', doc: '📄', archive: '🗜️' }
const typeLabel = computed(() => TYPE_LABEL[typeView.value] || '')

/// 分类视图现在是平铺列表，按「所在目录 + 文件名」排：
/// 同一个文件夹的挨着，读起来才不乱。分组那套已经拆了。
/// 请求序号：切换得比接口快时，晚到的旧响应不能盖住新页面。
/// （2026-12-01 实测：分类页来回点时，根目录列表会盖掉分类结果。）
let reqSeq = 0

async function refreshType(type = typeView.value) {
  if (!type) return
  const seq = ++reqSeq
  loading.value = true
  try {
    const d = await api.byType(type, 200)
    if (seq !== reqSeq) return
    // 按所在目录聚在一起（同一个文件夹的挨着），再按名字排 ——
    // 分类页不是一棵树，但也不能乱成一锅粥，"同目录相邻"是它能读的最低要求。
    items.value = (d.items || []).sort((a, b) =>
      (a.path || '').localeCompare(b.path || '', 'zh') || a.name.localeCompare(b.name, 'zh'))
  } catch (e) {
    console.warn(e)
  } finally {
    if (seq === reqSeq) loading.value = false
  }
}

/// 换分类时重新拉一次；清掉选中，否则批量操作会作用到看不见的行
// 用回调给的 newValue，不要在里面读 typeView ——
// 实测（2026-12-01）：切换分类时这个 watch 确实触发了，但同一次刷新里
// route.query 还没落到 computed 上，`typeView.value` 仍是空的，
// 于是 `if (!typeView.value) return` 直接把请求吞了，页面停在上一类的数据。
watch(() => route.query.type, (nv) => {
  const t = String(nv || '')
  // 先发请求，再做清理：清理里任何一步抛异常，也挡不住数据刷新。
  // 从分类点回「我的文件」时 t 是空串，必须回去拉目录列表 ——
  // 之前这里 `if (!t) return` 直接吞掉，页面就停在上一类的数据上（2026-12-01 实测）。
  if (t) refreshType(t)
  else refresh('')
  try {
    clearPick()
    search.value = ''
  } catch (e) {
    console.warn('[type] reset failed', e)
  }
})

async function refresh(type = String(route.query.type || '')) {
  if (view.value === 'trash') return openTrash()
  // 直接读地址栏（或调用方传进来的值），不读 computed：
  // watch 里见过 computed 还没跟上的情况，挂载时同理会漏判，
  // 结果就是分类页显示了根目录、或切回「我的文件」还停在分类数据上。
  const t0 = String(type || '')
  if (t0) return refreshType(t0)
  searching.value = false
  const seq = ++reqSeq
  loading.value = true
  try {
    const d = await api.list(currentId.value, orderBy.value, dir.value)
    if (seq !== reqSeq) return
    items.value = d.items || []
    // 根目录本身的 id 前端拿不到（列表只给子项），从子项的 parentId 反推，
    // 拖到面包屑「我的文件」时要用它，传 0 后端不认（2026-12-01 实测）。
    if (rootId.value == null && !trail.value.length && items.value.length) {
      rootId.value = items.value[0].parentId
    }
    await loadMe()
    await loadStarred()
  } catch (e) {
    console.warn(e)
  } finally {
    loading.value = false
  }
}

async function openTrash() {
  view.value = 'trash'
  // 同步到地址栏：从别的页面点「回收站」是 router.push('/?view=trash')，
  // 反过来在这里也补上 query，两者保持一致，刷新后仍停在回收站。
  if (router.currentRoute.value.query.view !== 'trash') {
    router.replace({ path: '/', query: { view: 'trash' } })
  }
  // 从侧栏重新点「回收站」= 回到回收站最外层，别停在上次进去的那个子目录里
  trashTrail.value = []
  searching.value = false
  menuFor.value = null
  loading.value = true
  try {
    items.value = await api.trashList()
    // 保留天数从后端问，不写死在前端
    api.trashSummary()
      .then(s => { if (s && s.retentionDays) trashDays.value = s.retentionDays })
      .catch(() => { /* 拿不到就用默认值，不影响列表展示 */ })
    await loadMe()
  } catch (e) {
    items.value = []
  } finally {
    loading.value = false
  }
}

function goHome() {
  view.value = 'files'
  clearPick()          // 换了目录，选中集合作废（否则批量删会删到看不见的东西）
  // 从回收站回文件列表时把 query 去掉，否则刷新会又跳回回收站
  if (router.currentRoute.value.query.view) {
    router.replace({ path: '/', query: {} })
  }
  currentId.value = null
  trail.value = []
  keyword.value = ''
  refresh()
}

function jumpTo(i) {
  const t = trail.value[i]
  clearPick()
  trail.value = trail.value.slice(0, i + 1)
  currentId.value = t.id
  refresh()
}

function open(node) {
  view.value = 'files'
  clearPick()
  currentId.value = node.id
  trail.value = [...trail.value, node]
  menuFor.value = null
  refresh()
}

function onItemClick(it) {
  if (suppressClick) { suppressClick = false; return }   // 长按出菜单后吞掉补发的 click
  // 框选松手那一下的补发 click：不吃掉的话刚框中的行会被 toggle 掉
  if (mqMoved) { mqMoved = false; return }
  if (menuFor.value) { menuFor.value = null; return }
  // 有选中项时，点行 = 继续勾选/取消，不再触发进目录。
  // 否则「全选之后想取消一个」会变成「进了那个文件夹」，很恼人。
  if (view.value !== 'trash' && picked.value.size > 0) { togglePick(it); return }
  if (view.value === 'trash') {
    // 回收站里点文件夹也能进去看（和双击同一个动作）
    if (it.kind === 'dir') enterTrashDir(it)
    return
  }
  if (it.kind === 'dir') open(it)
}

// ---------- 右键菜单 ----------
async function openCtx(node, ev) {
  menuFor.value = null
  // 先记坐标，等 DOM 出来再量尺寸决定是否翻转到鼠标左上
  ctxMenu.value = { node, x: ev.clientX, y: ev.clientY }
  await nextTick()
  const el = ctxEl.value
  if (!el) return
  const r = el.getBoundingClientRect()
  let x = ev.clientX, y = ev.clientY
  // 贴边时翻到另一侧，否则菜单会出框看不见
  if (x + r.width > window.innerWidth - 8) x = Math.max(8, ev.clientX - r.width)
  if (y + r.height > window.innerHeight - 8) y = Math.max(8, ev.clientY - r.height)
  ctxStyle.value = { left: x + 'px', top: y + 'px' }
}

/** 点了菜单项：先关菜单，再执行动作。有 node 就传进去，没有就无参调用。 */
function ctxDo(fn) {
  const node = ctxMenu.value?.node
  ctxMenu.value = null
  if (node) fn(node)
  else fn()
}

function enterDir(it) { open(it) }

/// 进目录 / 回上级都走这里：换了一个目录，选中集合就没意义了，必须清掉。
/// 不清的话「在 A 目录全选 → 进 B 目录」会带着一堆看不见的选中项，
/// 批量删除时删掉的是 A 里的东西，用户根本不知道自己勾了什么。
function clearPickOnNav() { clearPick() }

/* ---------------- 回收站：进去看 + 单条恢复 ----------------
   删掉一个文件夹后，回收站只列它这一条（不列里面的东西，否则一个文件夹
   能炸出几百行）。但要能进去挑一两个救回来，所以加了这条路径。

   单条恢复时父目录可能还在回收站里，后端会把父目录链自动重建出来
   （见 FileService.restoreOne），前端只管刷新。 */
async function enterTrashDir(it) {
  if (!it || it.kind !== 'dir') return
  trashTrail.value = [...trashTrail.value, { id: it.id, name: it.name }]
  await loadTrashChildren(it.id)
}

async function loadTrashChildren(dirId) {
  menuFor.value = null
  loading.value = true
  try {
    items.value = await api.trashChildren(dirId)
  } catch (e) {
    showToast(e.message || '读取失败', 'err')
    items.value = []
  } finally {
    loading.value = false
  }
}

/// 回到回收站上一层
async function trashUp() {
  if (!trashTrail.value.length) return
  trashTrail.value = trashTrail.value.slice(0, -1)
  if (trashTrail.value.length) {
    await loadTrashChildren(trashTrail.value[trashTrail.value.length - 1].id)
  } else {
    await openTrash()
  }
}

/// 面包屑：回到第 i 层（点「回收站」本身走 trashUp）
async function trashBackTo(i) {
  trashTrail.value = trashTrail.value.slice(0, i + 1)
  await loadTrashChildren(trashTrail.value[trashTrail.value.length - 1].id)
}

async function restoreOne(it) {
  try {
    await api.restoreOne(it.id)
    showToast(`已恢复「${it.name}」`)
    // 留在原地刷新：用户常常要连续挑好几个
    if (trashTrail.value.length) {
      await loadTrashChildren(trashTrail.value[trashTrail.value.length - 1].id)
    } else {
      await openTrash()
    }
  } catch (e) {
    showToast(e.message || '恢复失败', 'err')
  }
}

function closeCtx(e) {
  if (!ctxMenu.value) return
  // 点在菜单内部不关（交给 ctx-item 自己处理）
  if (e && e.target && e.target.closest && e.target.closest('.ctx-menu')) return
  ctxMenu.value = null
}

function fmtSize(n) {
  if (n == null) return '—'
  if (n < 1024) return n + ' B'
  if (n < 1048576) return (n / 1024).toFixed(1) + ' KB'
  if (n < 1073741824) return (n / 1048576).toFixed(1) + ' MB'
  return (n / 1073741824).toFixed(2) + ' GB'
}

function fmtTime(s) {
  if (!s) return '—'
  const d = new Date(s)
  const p = (x) => String(x).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

function setSort(key) {
  if (orderBy.value === key) dir.value = dir.value === 'asc' ? 'desc' : 'asc'
  else { orderBy.value = key; dir.value = 'asc' }
  refresh()
}

async function doSearch() {
  const q = keyword.value.trim()
  if (!q) { refresh(); return }
  loading.value = true
  searching.value = true
  searchKw.value = q
  menuFor.value = null
  try {
    const d = await api.search(q)
    items.value = d.items || []
    await loadStarred()
  } catch (e) {
    items.value = []
  } finally {
    loading.value = false
  }
}

function clearSearch() {
  keyword.value = ''
  searching.value = false
  refresh()
}

async function newFolder() {
  openPrompt({
    title: '新建文件夹',
    placeholder: '文件夹名称',
    okText: '创建',
    value: '',
    submit: async (name) => {
      await api.mkdir(currentId.value, name)
      await refresh()
    },
  })
}

/** 轻提示：2.6 秒后自动消失，不阻塞页面 */
function showToast(text, kind = 'info') {
  toast.value = { text, kind }
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => { toast.value = null }, 2600)
}

// ---------- 通用输入框 / 确认框 ----------
function openPrompt(cfg) {
  promptBox.value = { hint: '', placeholder: '', okText: '确定', busy: false, err: '', ...cfg }
  nextTick(() => promptInput.value && promptInput.value.focus())
}

function closePrompt() {
  if (promptBox.value && promptBox.value.busy) return
  promptBox.value = null
}

async function doPrompt() {
  const b = promptBox.value
  if (!b || b.busy) return
  const v = (b.value || '').trim()
  // 名字类校验放在这里统一做，比每个调用点各写一遍靠谱
  if (!v) { b.err = '不能为空'; return }
  if (/[\\/:*?"<>|]/.test(v)) { b.err = '不能包含 / \\ : * ? " < > |'; return }
  if (v.length > 120) { b.err = '名字太长（最多 120 字）'; return }
  b.err = ''
  b.busy = true
  try {
    await b.submit(v)
    promptBox.value = null
  } catch (e) {
    b.err = e.message || '操作失败'
    b.busy = false
  }
}

/** 确认框：run 返回 Promise 就等它，抛错就提示 */
function askConfirm(cfg) { confirmBox.value = { okText: '确定', danger: false, ...cfg } }

async function runConfirm() {
  const c = confirmBox.value
  if (!c) return
  confirmBox.value = null
  try { await c.run() } catch (e) { showToast(e.message || '操作失败', 'err') }
}

function pickUpload() { fileInput.value?.click() }

// ---------- 新建菜单 ----------
function newAction(kind) {
  newMenu.value = false
  if (kind === 'upload-files') { pickUpload(); return }
  if (kind === 'upload-folder') { folderInput.value?.click(); return }
  if (kind === 'mkdir') { newFolder(); return }
  if (kind === 'readme') { createReadme(); return }
}

/** 新建 README：不新增后端接口，直接上传一个带初始内容的文本文件 */
function createReadme() {
  openPrompt({
    title: '新建 README',
    hint: '会创建一个 Markdown 文件，可以直接在里面写',
    value: 'README.md',
    okText: '创建',
    submit: async (name) => {
      if (!/\.(md|markdown)$/i.test(name)) name += '.md'
      const body = `# ${name.replace(/\.(md|markdown)$/i, '')}\n\n`
      const file = new File([body], name, { type: 'text/markdown' })
      await uploadOne(file)
      newMenu.value = false
    },
  })
}

// ---------- 右侧竖栏菜单 ----------
function railMenuAction(kind) {
  if (kind === 'profile') { showToast('个人主页还在做，先把用户信息放在这里'); railOpen.value = false; return }
  if (kind === 'settings') { showToast('设置页还没做'); return }
  if (kind === 'theme') { showToast('主题切换还没做'); return }
  if (kind === 'switch') {
    askConfirm({
      title: '切换账号',
      text: '切换会退出当前账号，回到登录页重新登录。确定吗？',
      okText: '去登录页',
      run: async () => { await logout() },
    })
    return
  }
  if (kind === 'logout') {
    askConfirm({
      title: '退出登录',
      text: '确定退出当前账号？',
      okText: '退出',
      danger: true,
      run: async () => { await logout() },
    })
  }
}

async function onPick(ev) {
  const files = [...ev.target.files]
  ev.target.value = ''
  for (const f of files) {
    // 选文件夹时浏览器会给出 webkitRelativePath（如 "相册/2024/a.jpg"）。
    // 只靠文件名会把所有文件平铺在根目录，所以先按路径逐级建目录。
    const rel = f.webkitRelativePath || ''
    if (rel) await uploadWithDir(f, rel)
    else await uploadOne(f)
  }
}

/** 按相对路径把目录建出来，再往最深一级上传 */
async function uploadWithDir(file, rel) {
  const parts = rel.split('/').filter(Boolean)
  const dirs = parts.slice(0, -1)
  let parent = currentId.value
  for (const d of dirs) {
    parent = await ensureDir(parent, d)
    if (parent == null) return
  }
  await uploadOne(file, parent)
}

/** 目录已存在就复用，不存在就建。返回目录 id */
async function ensureDir(parentId, name) {
  try {
    const list = await api.list(parentId, 'name', 'asc')
    const items = list.items || []
    const hit = items.find(x => x.kind === 'dir' && x.name === name)
    if (hit) return hit.id
  } catch (e) { /* 列失败就继续往下建 */ }
  try {
    const r = await api.mkdir(parentId, name)
    return r && r.id != null ? r.id : null
  } catch (e) {
    showToast(`建目录「${name}」失败：${e.message}`, 'err')
    return null
  }
}

/* 桌面拖入上传：拖的是操作系统文件，行内拖拽拖的是节点，靠 dataTransfer.types 区分 */
function onWindowDragOver(e) {
  const types = e.dataTransfer && e.dataTransfer.types ? [...e.dataTransfer.types] : []
  if (!types.includes('Files')) return
  e.preventDefault()                       // 不拦就会被浏览器当成「打开文件」
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy'
  document.body.classList.add('dragging-files')
}

async function onWindowDrop(e) {
  const files = e.dataTransfer && e.dataTransfer.files ? [...e.dataTransfer.files] : []
  document.body.classList.remove('dragging-files')
  if (!files.length) return
  e.preventDefault()
  if (view.value !== 'files') { showToast('先回到「我的文件」再拖进来', 'err'); return }
  const parent = currentId.value
  for (const f of files) await uploadOne(f, parent)
  showToast(`已上传 ${files.length} 个文件`)
}

async function uploadOne(file, parent = currentId.value) {
  const key = file.name + '-' + Date.now() + '-' + Math.random().toString(36).slice(2, 6)
  const rec = { key, name: file.name, pct: 0 }
  uploads.value.push(rec)
  try {
    if (file.size <= CHUNK) {
      await api.uploadSmall(parent, file)
      rec.pct = 100
    } else {
      const total = Math.ceil(file.size / CHUNK)
      const sess = await api.createUpload(parent, file.name, file.size, CHUNK)
      let finished = 0, next = 0
      const CONC = 3
      async function worker() {
        while (true) {
          const idx = next++
          if (idx >= total) return
          const start = idx * CHUNK
          const blob = file.slice(start, Math.min(start + CHUNK, file.size))
          await api.putChunk(sess.id, idx, blob)
          finished++
          rec.pct = Math.round((finished / total) * 100)
        }
      }
      await Promise.all(Array.from({ length: Math.min(CONC, total) }, worker))
      await api.completeUpload(sess.id)
      rec.pct = 100
    }
    if (view.value === 'files') await refresh()
  } catch (e) {
    rec.pct = -1
  } finally {
    setTimeout(() => { uploads.value = uploads.value.filter(u => u.key !== key) }, 1600)
  }
}

function download(it) { window.open(downloadUrl(it.id), '_blank') }

/* ---------------- 发送到本机下载器 ----------------
   云盘自己不下载：把绝对地址推给用户电脑上的多线程下载器（Gopeed 等）。
   注意必须是绝对地址 —— 下载器是另一个进程，看不见本页的 origin。 */
function absDownloadUrl(it) { return location.origin + downloadUrl(it.id) }

async function sendToDownloader(nodes) {
  menuFor.value = null
  const list = (Array.isArray(nodes) ? nodes : [nodes]).filter(Boolean)
  const files = list.filter(n => n.kind === 'file')
  const skipped = list.length - files.length
  if (!files.length) {
    showToast('文件夹不能直接推送，先「打包下载」再解压', 'err')
    return
  }
  if (!isConfigured()) {
    showToast('还没配置本机下载器：设置 → 传输 → 本机下载器', 'err')
    return
  }
  try {
    const r = await pushTasks(files.map(n => ({ url: absDownloadUrl(n), name: n.name })))
    if (r.failed.length) {
      const names = r.failed.slice(0, 2).map(f => f.name).join('、')
      showToast(`${r.ok} 个已推送，${r.failed.length} 个失败：${names}`, 'err')
      return
    }
    showToast(`已推送 ${r.ok} 个任务到本机下载器${skipped ? `（跳过 ${skipped} 个文件夹）` : ''}`)
  } catch (e) {
    showToast(e.message || '推送失败', 'err')
  }
}

/// 选中若干项一起推
function pickSendToDownloader() {
  sendToDownloader(items.value.filter(n => picked.value.has(n.id)))
}

/**
 * 打包下载。POST 拿不到浏览器原生下载，只能 fetch 成 blob 再用 a[download] 触发保存。
 * 目录也能直接打包（后端会递归）。
 */
async function downloadZip(nodes, name) {
  menuFor.value = null
  ctxMenu.value = null
  if (!nodes || !nodes.length) return
  try {
    showToast('正在打包…', 'info')
    const res = await api.zipFiles(nodes.map(n => n.id), name || '打包下载')
    if (!res.ok) {
      // 后端在动流之前抛的错误仍是 JSON
      let msg = '打包失败'
      try { const j = await res.json(); msg = j.message || msg } catch (e) {}
      throw new Error(msg)
    }
    const blob = await res.blob()
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = (name || '打包下载') + '.zip'
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    setTimeout(() => URL.revokeObjectURL(url), 4000)
  } catch (e) {
    showToast(e.message || '打包失败', 'error')
  }
}

function toggleMenu(it) { menuFor.value = menuFor.value === it.id ? null : it.id }

async function doRename(it) {
  menuFor.value = null
  ctxMenu.value = null
  openPrompt({
    title: '重命名',
    hint: `原名称：${it.name}`,
    value: it.name,
    okText: '保存',
    submit: async (name) => {
      if (name === it.name) return
      await api.rename(it.id, name)
      await refresh()
    },
  })
}

async function togglePublic(it) {
  menuFor.value = null
  ctxMenu.value = null
  try {
    await api.setVisibility(it.id, !it.isPublic)
    await refresh()
    showToast(it.isPublic ? '已取消公开' : '已设为公开，游客可见', 'ok')
  } catch (e) {
    showToast(e.message || '操作失败', 'error')
  }
}

async function remove(it) {
  menuFor.value = null
  ctxMenu.value = null
  askConfirm({
    title: '移入回收站',
    text: `把「${it.name}」移入回收站？之后可以在回收站里恢复。`,
    okText: '移入回收站',
    danger: true,
    run: async () => {
      await api.trash(it.id)
      await refresh()
    },
  })
}

// ---------- 移动 ----------
async function openMove(it) {
  menuFor.value = null
  // 从根开始选目标，避免一进来就困在当前目录里
  moveBox.value = { node: it, trail: [], dirs: [], targetId: null }
  await loadDirs(null)
}

/* ---------- 权限设置面板（仅管理员） ---------- */

async function openAcl(it) {
  menuFor.value = null
  aclNode.value = it
  aclRows.value = []
  aclBusy.value = true
  try {
    // 已有规则 + 可授权的人，两件事一起拉
    const [rows, users] = await Promise.all([
      api.nodeAcl(it.id),
      api.listUsers('').catch(() => []),
    ])
    aclRows.value = rows || []
    aclUsers.value = (users || []).filter(u => u.role !== 'GUEST')
    // 表单预填：把「所有人」那条读出来，没有就用保守默认
    const everyone = (rows || []).find(r => r.userId === null)
    aclEveryone.value = everyone
      ? { browse: everyone.browse, preview: everyone.preview,
          download: everyone.download, upload: everyone.upload }
      : { browse: true, preview: true, download: false, upload: false }
    aclForm.value = { userId: '', browse: false, preview: false, download: false, upload: false }
  } catch (e) {
    showToast(e.message || '读权限失败', 'err')
  } finally {
    aclBusy.value = false
  }
}

async function saveAclEveryone() {
  if (!aclNode.value) return
  aclBusy.value = true
  try {
    await api.setNodeAclEveryone(aclNode.value.id, aclEveryone.value)
    showToast('已更新「所有人」权限', 'ok')
    await openAcl(aclNode.value)
  } catch (e) {
    showToast(e.message || '保存失败', 'err')
  } finally {
    aclBusy.value = false
  }
}

async function saveAclUser() {
  const uid = Number(aclForm.value.userId)
  if (!aclNode.value || !uid) { showToast('先选一个人', 'err'); return }
  aclBusy.value = true
  try {
    const { userId, ...perm } = aclForm.value
    await api.setNodeAclUser(aclNode.value.id, uid, perm)
    showToast('已保存该用户权限', 'ok')
    await openAcl(aclNode.value)
  } catch (e) {
    showToast(e.message || '保存失败', 'err')
  } finally {
    aclBusy.value = false
  }
}

async function revokeAclUser(row) {
  if (!aclNode.value) return
  aclBusy.value = true
  try {
    if (row.userId === null) await api.setNodeAclEveryone(aclNode.value.id, null)
    else await api.delNodeAclUser(aclNode.value.id, row.userId)
    showToast('已收回', 'ok')
    await openAcl(aclNode.value)
  } catch (e) {
    showToast(e.message || '收回失败', 'err')
  } finally {
    aclBusy.value = false
  }
}

async function loadDirs(parentId) {
  try {
    const d = await api.list(parentId, 'name', 'asc')
    moveBox.value.dirs = (d.items || []).filter(x => x.kind === 'dir')
    moveBox.value.targetId = parentId
  } catch (e) {
    moveBox.value.dirs = []
  }
}

async function dpEnter(d) {
  // 不许走进自身的子树，否则移动会成环
  const n = moveBox.value.node
  if (n.kind === 'dir' && d.path.startsWith(n.path + '/')) return
  moveBox.value.trail = [...moveBox.value.trail, d]
  await loadDirs(d.id)
}

async function dpGo() {
  moveBox.value.trail = []
  await loadDirs(null)
}

function dpJump(i) {
  const t = moveBox.value.trail[i]
  moveBox.value.trail = moveBox.value.trail.slice(0, i + 1)
  loadDirs(t.id)
}

async function doMove() {
  const box = moveBox.value
  try {
    await api.move(box.node.id, box.targetId)
    moveBox.value = null
    await refresh()
  } catch (e) { showToast(e.message, 'err') }
}

// ---------- 预览 ----------
function previewKind(name, mime) {
  const e = (name.split('.').pop() || '').toLowerCase()
  const m = (mime || '').toLowerCase()
  if (m.startsWith('image/') || ['png','jpg','jpeg','gif','webp','bmp'].includes(e)) return 'image'
  if (m.startsWith('video/') || ['mp4','webm','mov','mkv'].includes(e)) return 'video'
  if (m.startsWith('audio/') || ['mp3','wav','flac','m4a','ogg'].includes(e)) return 'audio'
  if (m === 'application/pdf' || e === 'pdf') return 'pdf'
  if (m.startsWith('text/') || ['md','txt','json','log','csv','py','js','css'].includes(e)) return 'text'
  return null
}

function canPreview(it) { return it.kind === 'file' && previewKind(it.name, it.mime) != null }

async function preview(it) {
  menuFor.value = null
  const kind = previewKind(it.name, it.mime)
  if (!kind) { showToast('这种文件不支持在线预览', 'err'); return }
  const url = previewUrl(it.id)

  if (kind === 'text') {
    // 文本自己 read 回来渲染，别丢进 iframe 显示原始字节
    try {
      const r = await fetch(url)
      if (!r.ok) throw new Error('HTTP ' + r.status)
      const text = await r.text()
      const MAX = 400 * 1024  // 超大文本截断，防止拖死浏览器
      previewBox.value = { node: it, kind, url,
        text: text.length > MAX
          ? text.slice(0, MAX) + `\n\n…（已截断，全文 ${text.length} 字符，请下载查看）`
          : text }
    } catch (e) { showToast('读取失败：' + e.message, 'err') }
    return
  }
  previewBox.value = { node: it, kind, url }
}

async function restore(it) {
  ctxMenu.value = null
  try { await api.restore(it.id); await openTrash(); showToast('已恢复') }
  catch (e) { showToast(e.message, 'err') }
}

/// 清空回收站：一次删掉所有顶层条目，磁盘同步释放。
/// 文案里不给「N 个文件」这种精确数 —— 回收站列表是顶层条目，
/// 报条目数比报文件数更贴合用户眼前看到的东西。
function emptyTrash() {
  ctxMenu.value = null
  askConfirm({
    title: '清空回收站',
    text: `回收站里的 ${items.value.length} 项将被永久删除，无法恢复。确定吗？`,
    okText: '清空',
    danger: true,
    run: async () => {
      const r = await api.emptyTrash()
      await openTrash()
      showToast(r.freedBytes > 0 ? `已清空，释放 ${sizeText(r.freedBytes)}` : '已清空')
    },
  })
}

/// 回收站里这一项还剩几天到期。trashedAt 由后端给，按保留天数倒计时。
/// 只用日期差、不用精确到小时：用户关心的是「明天还是后天没」，不是几点几分。
function daysLeft(it) {
  if (!it.trashedAt) return null
  const ms = trashDays.value * 86400000 - (Date.now() - new Date(it.trashedAt).getTime())
  return Math.max(0, Math.ceil(ms / 86400000))
}

function purge(it) {
  ctxMenu.value = null
  askConfirm({
    title: '彻底删除',
    text: `「${it.name}」将被永久删除，无法恢复。确定吗？`,
    okText: '彻底删除',
    danger: true,
    run: async () => {
      await api.purge(it.id)
      await openTrash()
    },
  })
}

/* ---------------- 批量操作 ----------------
   统一套路：确认 → 遍历 → 记失败 → 清选中 → 刷新。

   为什么每个都要 try/catch 而不是 Promise.all 一口气：
   Promise.all 有一个 reject 就整体抛错，剩下的根本不会执行，
   用户勾了 20 个结果只成功 3 个，还不知道哪 17 个没动过。
   逐个来，失败的记下来，最后一次性告诉用户「X 个成功，Y 个失败」。 */
async function runBatch(list, fn) {
  let ok = 0
  const failed = []
  for (const n of list) {
    try { await fn(n); ok++ } catch (e) { failed.push(n.name) }
  }
  clearPick()
  return { ok, failed }
}

function pickDownloadZip() {
  const list = pickedNodes.value
  if (!list.length) return
  const name = list.length === 1 ? list[0].name : `已选 ${list.length} 项`
  downloadZip(list, name)
}

function pickRemove() {
  const list = pickedNodes.value
  if (!list.length) return
  askConfirm({
    title: '移入回收站',
    text: `把这 ${list.length} 项移入回收站？之后可以恢复。`,
    okText: '移入回收站',
    danger: true,
    run: async () => {
      const { ok, failed } = await runBatch(list, n => api.trash(n.id))
      await refresh()
      reportBatch(ok, failed, '已移入回收站')
    },
  })
}

function pickPurge() {
  const list = pickedNodes.value
  if (!list.length) return
  askConfirm({
    title: '彻底删除',
    text: `这 ${list.length} 项将被永久删除，无法恢复。确定吗？`,
    okText: '彻底删除',
    danger: true,
    run: async () => {
      const { ok, failed } = await runBatch(list, n => api.purge(n.id))
      await openTrash()
      reportBatch(ok, failed, '已彻底删除')
    },
  })
}

/// 批量结果提示。全成功就报个数，有失败要说清是哪几个 ——
/// 「部分失败」不点名等于没说，用户还得自己一个一个试。
function reportBatch(ok, failed, okText) {
  if (!failed.length) {
    showToast(`${okText} ${ok} 项`)
    return
  }
  const names = failed.slice(0, 3).join('、') + (failed.length > 3 ? ` 等 ${failed.length} 项` : '')
  showToast(`${ok} 项成功，${failed.length} 项失败：${names}`, 'err')
}

function share(it) {
  shareBox.value = { node: it, password: '', hours: null, result: null }
}
async function doShare() {
  const s = shareBox.value
  try {
    const r = await api.createShare(s.node.id, s.password || null, s.hours || null, null)
    const page = `${location.origin}/s/${r.share.id}`
    // 直链喂给下载器用，目录没有（后端 /dl 只对单文件有效）
    const direct = directLink(r.share, r.node?.kind || s.node.kind, s.password)
    // 二维码先编码分享页：扫码的人看到的是「这是什么文件」的页面，而不是直接开始下载
    s.result = { page, direct, qr: await qrDataUrl(page) }
  } catch (e) { showToast(e.message, 'err') }
}
function copy(txt) { navigator.clipboard.writeText(txt).then(() => showToast('已复制')) }

/// 把刚生成的直链推给本机下载器。直链是公开地址（带提取码），下载器不需要登录态。
async function pushShareDirect() {
  const s = shareBox.value
  if (!s?.result?.direct) return
  if (!isConfigured()) {
    showToast('还没配置本机下载器：设置 → 传输 → 本机下载器', 'err')
    return
  }
  try {
    await pushTasks([{ url: s.result.direct, name: s.node.name }])
    showToast('已推送到本机下载器')
  } catch (e) {
    showToast(e.message || '推送失败', 'err')
  }
}

/* ---------------- 历史版本 ----------------
   列表页面上看不到「这个文件有没有历史」，每次都拉一遍太浪费请求。
   所以做成打开弹窗时才拉：历史版本不是高频动作，多一次请求没人在意。 */
async function openVersions(it) {
  menuFor.value = null
  verBox.value = { node: it, items: [], loading: true, busy: false }
  try {
    const r = await api.listVersions(it.id)
    verBox.value.items = r.items || []
  } catch (e) {
    showToast(e.message || '读取历史版本失败', 'err')
    verBox.value.items = []
  } finally {
    if (verBox.value) verBox.value.loading = false
  }
}

async function doRestore(v) {
  const b = verBox.value
  if (!b || b.busy) return
  b.busy = true
  try {
    await api.restoreVersion(b.node.id, v.id)
    showToast('已恢复到这一版')
    // 回退本身会新增一条「回退前自动存档」，所以要重拉；列表里的 size/时间也变了
    await openVersions(b.node)
    await refresh()
  } catch (e) {
    showToast(e.message || '恢复失败', 'err')
    b.busy = false
  }
}

async function logout() {
  try { await api.logout() } catch (e) {}
  setToken('')
  router.push('/login')
}

function closeMenu(e) {
  if (!e.target.closest || !e.target.closest('.more-wrap')) menuFor.value = null
  // 新建菜单：点菜单外关掉（button 自己用 .stop 处理开关）
  if (newMenu.value && (!e.target.closest || !e.target.closest('.new-wrap'))) newMenu.value = false
}

/** Esc 逐层关闭：右键菜单 → ⋯ 菜单 → 预览 → 移动框 → 历史版本 */
function onKey(e) {
  if (e.key !== 'Escape') return
  if (promptBox.value) { closePrompt(); return }
  if (confirmBox.value) { confirmBox.value = null; return }
  if (ctxMenu.value) { ctxMenu.value = null; return }
  if (menuFor.value) { menuFor.value = null; return }
  if (previewBox.value) { previewBox.value = null; return }
  if (verBox.value) { verBox.value = null; return }
  if (moveBox.value) { moveBox.value = null }
}

/* ---------- 全局竖栏发起的搜索 ----------
 * 竖栏挂在 AppShell 上、五页共用，它调不到这里的 doSearch。
 * 于是分两条路进来，都落到 runSearch：
 *   - 已经在本页：App 派发 drive:search 事件
 *   - 在别的页：先跳到 /?q=xxx，这里挂载时读 query
 * 这样不会出现「在分享页输入搜索却没反应」。 */
function runSearch(q) {
  keyword.value = String(q || '').trim()
  if (!keyword.value) { refresh(); return }
  doSearch()
}

function onGlobalSearch(e) { runSearch(e.detail) }

/**
 * 跳到指定目录（parent=null 即根）。
 *
 * 这里不用 open(node)：那个函数要一个 node 对象，而竖栏只给了 id。
 * 走「设 currentId + 重取列表」这条最小路径，面包屑保持不动 ——
 * 因为从竖栏跳过来时用户没有「上一级」的上下文，硬造 trail 反而会
 * 拼出错误的面包屑（路径里某一级已经改名/移动过就对不上了）。
 */
async function jumpToParent(parentId) {
  const id = parentId == null || parentId === '' || parentId === 'null'
    ? null
    : Number(parentId)
  currentId.value = Number.isFinite(id) && id !== null ? id : null
  trail.value = []
  await refresh()
}

/* ---------- 竖栏里点「下载记录 / 收藏夹」的某一行 ----------
 * 和搜索同源：竖栏在壳上，够不到这里的列表，所以由它派事件进来。
 * 如果点的时候人在别的页，竖栏会先路由到 /?dir=...，这里挂载时
 * 由下面的 onMounted 读 query 并把 nodeId 接着处理。
 * 这里只做「高亮 + 滚到它」，不打开文件 —— 用户点的意图是「找到它」。 */
/**
 * 高亮并滚到某一行。
 *
 * 不能只等一次 nextTick：从竖栏跳过来时 refresh() 还在飞，行还没渲染，
 * nextTick 那一刻 DOM 里没有目标节点，查不到就永远不闪了。
 * 所以用「最多试 12 次、每次隔 100ms」的短轮询，行一出现就停。
 */
function focusNode(nodeId, tries = 0) {
  if (!nodeId) return
  const el = document.querySelector(`.row[data-node-id="${nodeId}"]`)
  if (el) {
    el.scrollIntoView({ block: 'center', behavior: 'smooth' })
    el.classList.add('flash')
    setTimeout(() => el.classList.remove('flash'), 1400)
    return
  }
  if (tries < 12) setTimeout(() => focusNode(nodeId, tries + 1), 100)
}

function onFocusNode(e) { focusNode(e.detail?.nodeId) }

onMounted(() => {

  // 从桌面把文件拖进窗口 = 上传到当前目录（网盘基础操作，2026-12-01 补）
  window.addEventListener('dragover', onWindowDragOver)
  window.addEventListener('drop', onWindowDrop)
  window.addEventListener('drive:search', onGlobalSearch)
  window.addEventListener('drive:focus-node', onFocusNode)

  // 带 ?view=trash 进来（比如在「我的分享」页点了回收站）就直接进回收站。
  // 注意要用 openTrash 而不是 refresh，两者取的数据源不同。
  const wantTrash = router.currentRoute.value.query.view === 'trash'
  const wantQ = router.currentRoute.value.query.q
  const wantParent = router.currentRoute.value.query.parent
  const wantDir = router.currentRoute.value.query.dir
  const wantNode = router.currentRoute.value.query.node

  if (wantTrash) {
    openTrash()
  } else if (wantQ) {
    runSearch(wantQ)          // 从其他页面的竖栏搜过来
  } else if (wantDir || wantNode) {
    // 点竖栏里的记录跳过来：先确认自己在文件视图，再进到目标目录并高亮。
    // 用 parent=null 表示根目录，所以这里不能靠「wantParent 存在」判断 ——
    // 根目录的 parent 是空，query 里就没有 parent 这个键。
    view.value = 'files'
    keyword.value = ''
    jumpToParent(wantParent).then(() => {
      if (wantNode) focusNode(Number(wantNode))
    })
  } else {
    refresh()
  }

  // 入场：整页从薄雾里显形，侧栏与主区分层错开
  if (!SKIP_INTRO) {
    entering.value = true
    // 只播一次：回到本页（切目录、进出子页）不再重来
    try { sessionStorage.setItem('drive_intro_played', '1') } catch { /* 隐私模式忽略 */ }
    // 必须晚于最长的那条动画（.main 1.06s），否则 class 被摘掉、动画半路断掉
    setTimeout(() => { entering.value = false }, 1200)
  }

  document.addEventListener('click', closeMenu)
  document.addEventListener('click', closeCtx)
  // 右键用 capture 阶段：先关掉旧菜单，再让目标自己的 handler 打开新菜单。
  // 用冒泡会被自己关掉（新菜单刚设上就被这个监听清空）——踩过。
  document.addEventListener('contextmenu', closeCtx, true)
  document.addEventListener('scroll', closeCtx, true)
  document.addEventListener('keydown', onKey)
})
onUnmounted(() => {
  window.removeEventListener('dragover', onWindowDragOver)
  window.removeEventListener('drop', onWindowDrop)
  document.removeEventListener('click', closeMenu)
  document.removeEventListener('click', closeCtx)
  document.removeEventListener('contextmenu', closeCtx, true)
  document.removeEventListener('scroll', closeCtx, true)
  document.removeEventListener('keydown', onKey)
})
</script>

<style scoped>



/* ---------- 顶栏「新建」按钮：圆角方框 + 粗十字 ---------- */
.new-wrap { position: relative; }
.new-fab {
  width: 34px; height: 34px; border-radius: 10px;
  border: 1px solid var(--line); background: #fff;
  display: grid; place-items: center; padding: 0;
  transition: background .18s, border-color .18s, box-shadow .18s, transform .18s;
}
.new-fab svg {
  width: 17px; height: 17px; fill: none; stroke: var(--ink);
  stroke-width: 2.6; stroke-linecap: round;
  transition: transform .22s cubic-bezier(.3, .6, .35, 1);
}
.new-fab:hover { border-color: #cfd6ea; background: #f7f8fc; box-shadow: 0 2px 8px rgba(20,26,48,.08); }
.new-fab.open { background: #f0f3ff; border-color: #b9c4f5; }
.new-fab.open svg { transform: rotate(45deg); }

.new-menu {
  position: absolute; right: 0; top: 42px; z-index: 60;
  min-width: 176px; padding: 5px;
  background: #fff; border: 1px solid var(--line); border-radius: 11px;
  box-shadow: 0 14px 34px rgba(20, 26, 48, .16), 0 2px 6px rgba(20, 26, 48, .06);
}
.new-item {
  display: flex; align-items: center; gap: 9px;
  padding: 8px 10px; border-radius: 8px; font-size: 14px; cursor: pointer;
  transition: background .14s;
}
.new-item:hover { background: #f3f5fd; }
.ni-ic { font-style: normal; font-size: 14px; width: 16px; text-align: center; }
.new-sep { height: 1px; background: var(--line); margin: 4px 2px; }
.new-pop-enter-active { transition: opacity .16s ease, transform .18s cubic-bezier(.3, .6, .35, 1); }
.new-pop-leave-active { transition: opacity .1s ease, transform .1s ease; }
.new-pop-enter-from, .new-pop-leave-to { opacity: 0; transform: translateY(-6px) scale(.97); }

/* ---------- 进入主页的显化动画 ----------
   显形要慢到能看见：整页从浓雾里一层层浮出来，约 1.2 秒。
   起点 0.15、模糊 14px —— 一开始只是隐约轮廓，然后逐步收紧、减雾、落定。

   曲线教训：cubic-bezier(.16,.72,...) 这类「前段极快」的曲线，会让进度在
   中段就冲到顶然后停住 —— 实测 opacity 卡在 0.46 不动了 260ms，看着像卡顿。
   改成分段均匀的关键帧 + 温和曲线，全程都在变化。 */
@keyframes shell-rise {
  0%   { opacity: .15; filter: blur(14px)  saturate(.75); transform: scale(1.022); }
  20%  { opacity: .34; filter: blur(10.5px) saturate(.82); transform: scale(1.017); }
  40%  { opacity: .55; filter: blur(7px)   saturate(.88); transform: scale(1.012); }
  60%  { opacity: .74; filter: blur(4.2px) saturate(.93); transform: scale(1.007); }
  80%  { opacity: .90; filter: blur(1.9px) saturate(.97); transform: scale(1.003); }
  100% { opacity: 1;   filter: blur(0)     saturate(1);    transform: scale(1); }
}
/* 侧栏与主区各自错开一点，让显形有「层层展开」的层次，不是一块雾整体散开 */
@keyframes side-rise {
  0%   { opacity: 0;    transform: translateX(-16px); }
  100% { opacity: 1;    transform: none; }
}
.content.intro-main { animation: main-rise .92s cubic-bezier(.3, .55, .4, .95) .16s both; }
@keyframes main-rise {
  0%   { opacity: 0;   transform: translateY(14px); }
  100% { opacity: 1;   transform: none; }
}

@media (prefers-reduced-motion: reduce) {
}


.plus { font-size: 17px; line-height: 1; margin-top: -1px; }


.bar { height: 5px; background: #e3e6f0; border-radius: 4px; overflow: hidden; }
.bar-in { height: 100%; border-radius: 4px;
          background: linear-gradient(90deg, var(--brand), #8b9bff); transition: width .35s; }

.avatar {
  width: 32px; height: 32px; border-radius: 50%; flex-shrink: 0;
  background: linear-gradient(135deg, var(--brand), #8b5cf6);
  color: #fff; display: grid; place-items: center; font-weight: 600; font-size: 14px;
}
.who { flex: 1; min-width: 0; }
.name { font-size: 14px; font-weight: 600; }
.mail { font-size: 11.5px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.icon-btn {
  width: 30px; height: 30px; border-radius: 8px; border: 1px solid var(--line);
  background: #fff; color: var(--ink-3); font-size: 15px; display: grid; place-items: center;
}
.icon-btn:hover { border-color: #cfd4e4; color: var(--ink); background: #fafbff; }

.home-page {
  /* 这一层是「主区里的横向容器」：左边内容、右边竖栏。
     AppShell 给的 .main 是纵向 flex，所以这里必须自己声明横向，
     否则竖栏会被挤到内容下面变成左右两段。 */
  flex: 1;
  display: flex;
  flex-direction: row;
  min-height: 0;
  overflow: hidden;
  padding: 0;            /* 覆盖通用 .page 的 padding */
}
.content { flex: 1; display: flex; flex-direction: column; overflow: hidden; min-height: 0; }

.topbar {
  display: flex; align-items: center; justify-content: space-between; gap: 16px;
  padding: 15px 34px; background: #fff; border-bottom: 1px solid var(--line);
}
.crumbs { display: flex; align-items: center; gap: 7px; font-size: 14.5px;
          min-width: 0; overflow: hidden; }
.crumb { cursor: pointer; color: var(--ink-3); white-space: nowrap;
         overflow: hidden; text-overflow: ellipsis; max-width: 180px; }
.crumb:hover { color: var(--brand); }
.crumb.cur { color: var(--ink); font-weight: 600; cursor: default; }
.sep { color: #ced3e2; }

.top-actions { display: flex; align-items: center; gap: 8px; flex-shrink: 0; }
.search-box {
  display: flex; align-items: center; gap: 6px; height: 32px; padding: 0 10px;
  background: #f5f6fb; border: 1px solid transparent; border-radius: 9px;
  width: 210px; transition: .16s;
}
.search-box:focus-within { background: #fff; border-color: var(--brand);
                           box-shadow: 0 0 0 3px rgba(91,108,255,.10); }
.search-ic { color: var(--ink-3); font-size: 15px; }
.search-box input { flex: 1; border: 0; background: transparent; outline: none;
                    font-size: 14px; color: var(--ink); min-width: 0; }
.search-box input::placeholder { color: var(--ink-3); }
.clear { border: 0; background: transparent; color: var(--ink-3); font-size: 15px;
         line-height: 1; padding: 0 2px; }

.bar-info {
  display: flex; align-items: center; justify-content: space-between;
  padding: 11px 34px 8px; font-size: 14px; gap: 12px; flex-shrink: 0;
}
.right-side { display: flex; align-items: center; gap: 10px; }
.sort-group { display: flex; align-items: center; gap: 4px; }
.sort-btn {
  border: 0; background: transparent; color: var(--ink-3); font-size: 14px;
  padding: 4px 9px; border-radius: 7px; transition: .15s;
}
.sort-btn:hover { background: #eef0f8; color: var(--ink); }
.sort-btn.on { background: var(--brand-soft); color: var(--brand-deep); font-weight: 600; }
.sort-btn i { font-style: normal; margin-left: 3px; font-size: 11.5px; }

.list { flex: 1; overflow-y: auto; padding: 0 34px 30px; }

/* 表头：列宽必须与 .row 完全一致，否则文字会跟数据错位 */
.thead {
  display: flex; align-items: center; gap: 12px; padding: 0 14px 7px;
  font-size: 12.5px; color: var(--ink-3); position: sticky; top: 0;
  background: var(--bg); z-index: 5;
}

/* ---- 多选 ----
   复选框列固定窄宽，表头和行必须用同一个值，否则两行对不齐。 */
.th-pick { flex: 0 0 16px; display: flex; align-items: center; }
.row-pick { flex: 0 0 16px; display: flex; align-items: center; justify-content: center; }
.pick-box {
  width: 15px; height: 15px; cursor: pointer; margin: 0;
  accent-color: var(--brand);
}
/* 勾中的行给一层淡底：光看小方框，滚动时容易忘了哪些已经勾了 */
.row.row-picked { background: #f5f8ff; }
.row.row-picked:hover { background: #eef3ff; }

.pick-bar {
  display: flex; align-items: center; gap: 8px;
  padding: 7px 14px; margin-bottom: 6px;
  background: #f3f6ff; border: 1px solid #dde5ff; border-radius: 10px;
  font-size: 13px; color: var(--ink-2);
  /* 钉在顶部：勾了一屏文件后，执行按钮不该被滚走 */
  position: sticky; top: 0; z-index: 6;
}
.pick-count b { color: var(--brand); font-size: 14px; }
.pick-sep { width: 1px; height: 14px; background: #d5ddf5; }
.pick-spacer { flex: 1; }
.pick-btn {
  height: 26px; padding: 0 10px; border-radius: 7px;
  border: 1px solid var(--line); background: #fff;
  color: var(--ink-2); font-size: 12.5px; cursor: pointer;
  transition: .15s;
}
.pick-btn:hover { border-color: var(--brand); color: var(--brand); }
.pick-btn.danger { color: var(--danger); border-color: #f0d4d4; }
.pick-btn.danger:hover { background: #fff6f5; border-color: var(--danger); }
.pickbar-enter-active, .pickbar-leave-active { transition: opacity .16s, transform .16s; }
.pickbar-enter-from, .pickbar-leave-to { opacity: 0; transform: translateY(-4px); }
.th { white-space: nowrap; user-select: none; }
/* 名称表头横跨「图标 + 文件名」两列，这样文字起点和文件名左缘对齐 */
.th-name-group { flex: 1 1 0; min-width: 144px; cursor: pointer; display: flex;
                 align-items: center; gap: 12px; }
.th-icon-inline { width: 24px; flex-shrink: 0; }
.th-path { flex: 1 1 0; min-width: 60px; }
.th-type { flex: 0 0 56px; text-align: right; }
.th-size { flex: 0 0 70px; text-align: right; cursor: pointer; }
.th-time { flex: 0 0 78px; text-align: right; cursor: pointer; }
.th i, .sort-btn i { font-style: normal; margin-left: 3px; font-size: 11.5px; }
.th-name:hover, .th-size:hover, .th-time:hover { color: var(--ink); }
.th-ops { flex: 0 0 132px; text-align: right; }
@media (max-width: 1100px) { .th-time, .row-time { display: none; } }
@media (max-width: 900px) { .th-type, .row-type { display: none; } }
.row {
  display: flex; align-items: center; gap: 12px; padding: 10px 14px;
  background: #fff; border: 1px solid #eef0f7; border-radius: 10px;
  margin-bottom: 7px; transition: .14s; cursor: pointer; font-size: 14px;
}
.row:hover { border-color: #d8dcef; box-shadow: 0 2px 10px rgba(22,25,42,.05); }
.row { position: relative; }
.row-icon { font-size: 19px; line-height: 1; width: 24px; text-align: center; flex-shrink: 0; }
/* 有缩略图时图标列加宽一点，但只在图片行生效，其余行保持原宽度 */
.row-icon.has-thumb { width: 36px; display: flex; align-items: center; justify-content: center; }
.row-thumb {
  width: 34px; height: 26px; object-fit: cover; border-radius: 5px;
  background: #f1f3f8; border: 1px solid var(--line); display: block;
}
/* 名称是主信息，必须优先拿宽度：flex-basis 0 + 高 grow + min-width 下限，
   否则窄窗口下会被固定列挤成 0（实测 766px 窗口时宽度真的是 0）。 */
.row-name { flex: 1 1 0; min-width: 120px; font-weight: 500; overflow: hidden;
            text-overflow: ellipsis; white-space: nowrap; }
/* 拖曳反馈：拖动中的行淡出、能接住的文件夹整行描边 */
.row-dragging { opacity: .45; }
.row.drop-target {
  background: rgba(91, 127, 185, .12);
  box-shadow: inset 0 0 0 1.5px rgba(91, 127, 185, .55);
  border-radius: 8px;
}
.crumb.crumb-drop { color: var(--brand); background: rgba(91,127,185,.12);
  border-radius: 6px; padding: 1px 5px; }
:global(body.dragging-files) .row.drop-target { cursor: copy; }

.row-path { flex: 1 1 0; min-width: 60px; font-size: 12.5px; overflow: hidden;
            text-overflow: ellipsis; white-space: nowrap; }
.row-type { flex: 0 0 56px; font-size: 12.5px; text-align: right; }
.row-size { flex: 0 0 70px; font-size: 12.5px; text-align: right; }
.row-time { flex: 0 0 78px; font-size: 12.5px; text-align: right; }
/* 回收站那列显示的是「N 天后清除」，比日期串长，得放宽，
   否则 78px 下会折成两行、把行高撑起来。
   3 天内到期的标红提示一下，别让人一觉醒来文件没了还不知道为什么。 */
.row-time .expiring { color: #d9483f; }
.list.trash-view .row-time { flex: 0 0 104px; }
/* 操作区不参与 flex 分配（绝对定位在右侧），改由 hover 覆盖，
   这样窄窗口下也不会把名称挤没。 */
/* 操作列固定占位，避免和大小列视觉粘连；hover 才完全显形 */
.row-ops { flex: 0 0 132px; display: flex; gap: 4px; justify-content: flex-end;
           opacity: .45; transition: opacity .14s; flex-shrink: 0; }
.row:hover .row-ops { opacity: 1; }
/* 窗口窄时隐藏次要列，保住名称 */
@media (max-width: 1100px) {
  .row-time { display: none; }
}
@media (max-width: 900px) {
  .row-type { display: none; }
}
.row:hover .row-ops { opacity: 1; }
.icon-only { padding: 0; width: 30px; justify-content: center; }

/* ===== 收藏星标 =====
   空星 = 未收藏，实心 + 琥珀 = 已收藏。
   星形路径本身是闭合的，所以未收藏时 fill:none 就只剩描边，
   收藏后 fill 上色即可 —— 不需要换两个图标。 */
.star-btn svg {
  width: 14px; height: 14px; fill: none; stroke: currentColor;
  stroke-width: 1.7; stroke-linejoin: round;
  transition: fill .16s ease, stroke .16s ease, transform .12s ease;
}
.star-btn:hover svg { transform: scale(1.12); }
.star-btn.on { color: #e8a33d; }
.star-btn.on svg { fill: #f5b942; stroke: #e8a33d; }

/* 从竖栏点记录跳过来时，目标行闪一下，否则满屏同色行看不出是哪一个 */
.row.flash {
  animation: rowFlash 1.4s ease;
}
@keyframes rowFlash {
  0%, 100% { background: transparent; }
  15%, 55% { background: #eef2ff; }
}

.more-wrap { position: relative; }
.menu {
  position: absolute; right: 0; top: 34px; min-width: 130px; z-index: 40;
  background: #fff; border: 1px solid var(--line); border-radius: 10px;
  box-shadow: 0 8px 26px rgba(22,25,42,.13); padding: 5px;
}
.menu-item { padding: 8px 11px; font-size: 14px; border-radius: 7px; cursor: pointer; }
.menu-item:hover { background: #f5f6fb; }
.menu-item.danger { color: var(--danger); }
.menu-item.danger:hover { background: #fff5f4; }
.menu-sep { height: 1px; background: var(--line); margin: 4px 0; }

/* ---------- 右键菜单 ---------- */
.ctx-menu {
  position: fixed; z-index: 900;
  /* 与 components/CtxMenu.vue 保持同一套尺寸。
     首页这条不受 `.page:not(.home-page) > *` 影响（Home 是 home-page），
     但四页之外要是有人再抽一份样式，数值必须一致，否则站内出现两种菜单。 */
  width: max-content; min-width: 160px; max-width: min(300px, calc(100vw - 24px));
  background: #fff; border: 1px solid var(--line); border-radius: 10px;
  box-shadow: 0 12px 32px rgba(20, 26, 48, .16), 0 2px 6px rgba(20, 26, 48, .06);
  padding: 5px; font-size: 14px; user-select: none;
  animation: ctx-in .09s ease-out;
}
@keyframes ctx-in {
  from { opacity: 0; transform: scale(.96) translateY(-2px); }
  to   { opacity: 1; transform: none; }
}
.ctx-item {
  padding: 8px 12px; border-radius: 7px; cursor: pointer;
  display: flex; align-items: center; gap: 6px;
}
.ctx-item:hover { background: #f2f4fb; }
.ctx-item.danger { color: var(--danger); }
.ctx-item.danger:hover { background: #fff5f4; }
.ctx-item.off { opacity: .4; cursor: default; }
.ctx-item.off:hover { background: transparent; }
.ctx-sep { height: 1px; background: var(--line); margin: 4px 2px; }

/* 右键选中的那一行给个底色，让人知道菜单作用在谁身上 */
.row.ctx-target { background: #f0f3ff; }

/* ---------- 移动对话框 ---------- */
.mask.darker { background: rgba(10, 14, 24, .72); }
.move-tip { font-size: 14px; margin: -6px 0 10px; }

/* ---------- 权限设置面板 ---------- */
.acl-tip { font-size: 13px; margin: -6px 0 14px; line-height: 1.6; }
.acl-sec { border-top: 1px solid var(--line); padding: 14px 0 4px; }
.acl-sec:first-of-type { border-top: none; padding-top: 0; }
.acl-sec-title { font-size: 13px; font-weight: 600; color: var(--ink); margin-bottom: 10px; }
.acl-grid { display: flex; flex-wrap: wrap; gap: 8px 20px; margin-bottom: 12px; }
.acl-chk {
  display: inline-flex; align-items: center; gap: 6px;
  font-size: 13px; color: var(--ink-2); cursor: pointer; user-select: none;
}
.acl-chk input { accent-color: var(--brand); cursor: pointer; }
.acl-row { margin-bottom: 10px; }
.acl-row .input { width: 100%; }
.acl-act { display: flex; justify-content: flex-end; padding-bottom: 6px; }
.acl-existing {
  display: flex; align-items: center; gap: 10px;
  padding: 8px 10px; border-radius: 8px; background: var(--bg);
  margin-bottom: 6px; font-size: 13px;
}
.acl-who { min-width: 88px; font-weight: 500; color: var(--ink); }
.acl-flags { display: flex; gap: 6px; flex: 1; flex-wrap: wrap; }
.acl-flags span {
  padding: 1px 7px; border-radius: 5px; font-size: 12px;
  color: var(--ink-3); background: var(--card); border: 1px solid var(--line);
}
/* 已授予的那一项要看得出来，否则「浏览 预览 下载 上传」四块灰字分不清开了哪几个 */
.acl-flags span.on { color: var(--brand); border-color: var(--brand); background: var(--brand-soft); }
.dir-picker { border: 1px solid var(--line); border-radius: 10px; overflow: hidden; }
.dp-crumb {
  display: flex; align-items: center; flex-wrap: wrap; gap: 2px;
  padding: 9px 12px; font-size: 14px; border-bottom: 1px solid var(--line);
  background: #fafbfd;
}
.dp-link { color: var(--accent); cursor: pointer; }
.dp-link:hover { text-decoration: underline; }
.dp-sep { color: var(--ink-3); }
.dp-list { max-height: 264px; overflow-y: auto; padding: 6px; }
.dp-item {
  display: flex; align-items: center; gap: 8px; padding: 8px 10px;
  border-radius: 8px; cursor: pointer; font-size: 14.5px;
}
.dp-item:hover { background: #f5f6fb; }
.dp-item.disabled { opacity: .35; cursor: not-allowed; }
.dp-item.disabled:hover { background: transparent; }
.dp-ic { font-size: 15px; }
.dp-nm { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dp-arrow { color: var(--ink-3); font-size: 15px; }
.dp-empty { padding: 18px 10px; text-align: center; font-size: 14px; }

/* ---------- 预览弹窗 ---------- */
.preview-modal {
  width: min(1040px, 94vw); max-height: 90vh; display: flex; flex-direction: column;
  background: #fff; border-radius: 14px; overflow: hidden;
  box-shadow: 0 24px 70px rgba(0, 0, 0, .45);
}
.pv-head {
  display: flex; align-items: center; gap: 12px; padding: 12px 16px;
  border-bottom: 1px solid var(--line); flex-shrink: 0;
}
.pv-name { flex: 1; font-size: 14.5px; font-weight: 500;
           overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pv-actions { display: flex; gap: 6px; flex-shrink: 0; }
.pv-body {
  flex: 1; min-height: 0; display: flex; align-items: center; justify-content: center;
  background: #f7f8fb; overflow: auto; padding: 16px;
}
.pv-body img { max-width: 100%; max-height: 76vh; object-fit: contain; border-radius: 6px; }
.pv-body video { max-width: 100%; max-height: 76vh; border-radius: 6px; }
.pv-body audio { width: 100%; max-width: 560px; }
.pv-body iframe { width: 100%; height: 76vh; border: 0; border-radius: 6px; background: #fff; }
.pv-body pre {
  width: 100%; align-self: flex-start; margin: 0; padding: 4px;
  font-size: 14px; line-height: 1.62; white-space: pre-wrap; word-break: break-word;
  font-family: ui-monospace, "Cascadia Code", Consolas, monospace; color: var(--ink);
}
.pv-unsupported { padding: 40px; font-size: 14px; }

/* 文件夹造型（2026-12-01）：纸夹 + 印章。
   两个路径：后片压暗、前片主色，合起来有厚度；印章是当前文字色，跟着主题走。 */
.folder-ic { width: 30px; height: 26px; display: block; transition: transform .16s ease; }
.folder-ic .folder-seal {
  font-size: 9.5px; fill: #fff; font-weight: 600; letter-spacing: .5px;
  user-select: none;
}
.row:hover .folder-ic { transform: translateY(-1px) scale(1.05); }
.row-icon.is-dir { filter: drop-shadow(0 1px 1.5px rgba(31, 36, 48, .12)); }

/* 悬停：整行轻抬 + 操作按钮浮现，鼠标移到哪一排哪一排亮，跟大平台网盘一个手感 */
.row { transition: background .14s ease, box-shadow .14s ease; }
.row:hover { background: var(--hover, rgba(90,110,160,.06)); box-shadow: inset 2px 0 0 var(--brand, #5b7fb9); }
.row .row-ops { opacity: .55; transition: opacity .14s ease; }
.row:hover .row-ops { opacity: 1; }
.row .row-actions button, .row .row-ops button { transition: color .12s ease, background .12s ease; }

/* 分类视图 · 按文件夹分组的卡片墙（2026-12-01）
   一个文件夹一段，段头是文件夹造型 + 名字 + 数量；下面一排卡片。
   卡片悬停上浮并露出下载键，和文件列表的手感保持一致。 */
.type-groups { padding: 4px 22px 28px; }
.tg-loading { padding: 40px 0; text-align: center; color: var(--muted, #8b93a3); font-size: 13px; }
.tg-sec { margin-bottom: 26px; }
.tg-sec-head { display: flex; align-items: center; gap: 9px; padding: 2px 2px 11px; }
.tg-sec-head .folder-ic { width: 26px; height: 22px; }
.tg-sec-name { font-size: 13.5px; font-weight: 600; color: inherit; letter-spacing: .2px; }
.tg-sec-count { font-size: 12px; color: var(--muted, #8b93a3); }
.tg-cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(178px, 1fr)); gap: 12px; }
.tg-card {
  position: relative; display: flex; flex-direction: column; gap: 9px;
  padding: 11px 11px 12px; border: 1px solid var(--border, rgba(31,36,48,.09));
  border-radius: 10px; background: var(--card, #fff); cursor: pointer;
  transition: transform .16s ease, box-shadow .16s ease, border-color .16s ease;
}
.tg-card:hover {
  transform: translateY(-2px);
  border-color: var(--brand, #5b7fb9);
  box-shadow: 0 6px 18px rgba(31, 36, 48, .1);
}
.tg-thumb {
  height: 86px; border-radius: 7px; overflow: hidden; display: flex;
  align-items: center; justify-content: center;
  background: linear-gradient(180deg, rgba(91,127,185,.06), rgba(91,127,185,.02));
}
.tg-thumb img { width: 100%; height: 100%; object-fit: cover; }
.tg-emoji { font-size: 27px; opacity: .85; }
.tg-meta { min-width: 0; }
.tg-name {
  font-size: 12.5px; line-height: 1.45; overflow: hidden;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical;
}
.tg-sub { margin-top: 4px; font-size: 11.5px; color: var(--muted, #8b93a3); }
.tg-dl {
  position: absolute; right: 8px; top: 8px; width: 26px; height: 26px;
  display: flex; align-items: center; justify-content: center; border-radius: 7px;
  background: rgba(255,255,255,.92); color: #4a5468; opacity: 0;
  transition: opacity .14s ease, background .14s ease, color .14s ease;
}
.tg-card:hover .tg-dl { opacity: 1; }
.tg-dl:hover { background: var(--brand, #5b7fb9); color: #fff; }
.tg-dl svg { width: 15px; height: 15px; fill: none; stroke: currentColor; stroke-width: 1.8;
             stroke-linecap: round; stroke-linejoin: round; }

/* 框选矩形。fixed + 视口坐标，跟手的是一整块，不做滚动补偿。
   颜色用淡墨而不是蓝 —— 和这套水墨主题一个调子，纯色块会显得很「浏览器默认」。 */
/* 底部状态栏：贴住内容区底边，不参与滚动 —— 滚到列表中间也知道选了几个 */
.status-bar {
  display: flex; align-items: center; gap: 14px;
  margin-top: 10px; padding: 8px 12px;
  border-top: 1px solid var(--border, rgba(128,128,128,.16));
  font-size: 12.5px; color: var(--ink-3, #6b7280);
}
.sb-item { white-space: nowrap; }
.sb-sel { color: var(--ink, #1f2430); font-weight: 600; }
.sb-spacer { flex: 1; }
.sb-tip { font-size: 12px; opacity: .7; }

.marquee {
  position: fixed; z-index: 60; pointer-events: none;
  border: 1px solid rgba(31, 36, 48, .45);
  background: rgba(31, 36, 48, .07);
  border-radius: 2px;
}
:global(body.mq-dragging) { user-select: none; -webkit-user-select: none; }
:global(body.mq-dragging) * { cursor: default !important; }

.empty, .empty-plain { flex: 1; display: grid; place-content: center;
                        text-align: center; color: var(--ink-3); font-size: 14px; gap: 8px; }
.empty-icon { font-size: 40px; opacity: .45; }

.uploads {
  position: fixed; right: 22px; bottom: 22px; width: 310px; z-index: 60;
  background: #fff; border: 1px solid var(--line); border-radius: 12px;
  box-shadow: 0 10px 34px rgba(22,25,42,.14); padding: 13px 15px;
}
.up-title { font-size: 14px; font-weight: 600; margin-bottom: 9px; color: var(--ink-2);
            display: flex; justify-content: space-between; }
.up-row { display: flex; align-items: center; gap: 8px; margin-bottom: 7px; font-size: 12.5px; }
.up-name { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.up-bar { width: 84px; height: 4px; background: #e6e8f0; border-radius: 3px;
          overflow: hidden; flex-shrink: 0; }
.up-in { height: 100%; background: var(--brand); transition: width .2s; }
.up-in.err { background: var(--danger); }
.up-pct { width: 32px; text-align: right; color: var(--ink-3); flex-shrink: 0; }

.mask { position: fixed; inset: 0; background: rgba(16,18,32,.38);
        display: grid; place-items: center; z-index: 100; backdrop-filter: blur(2px); }
.modal { background: #fff; border-radius: 14px; width: 400px; padding: 24px;
         box-shadow: 0 20px 60px rgba(22,25,42,.22); }
.modal h3 { margin: 0 0 18px; font-size: 15.5px; }
.modal label { display: block; margin-bottom: 13px; }
.modal label span { display: block; font-size: 13px; color: var(--ink-2); margin-bottom: 6px; }
.modal-foot { display: flex; justify-content: flex-end; gap: 8px; margin-top: 18px; }

/* ---- 历史版本 ---- */
.ver-modal { width: 470px; max-width: calc(100vw - 40px); }
.ver-tip { margin: -8px 0 14px; font-size: 12px; line-height: 1.6; }
.ver-empty { padding: 22px 0; text-align: center; font-size: 13px; color: var(--ink-2); }
.ver-empty-sub { margin-top: 6px; font-size: 12px; }
/* 历史可能很多，给个上限自己滚，别把弹窗撑到屏幕外 */
.ver-list { max-height: 330px; overflow-y: auto; margin: 0 -4px; padding: 0 4px; }
.ver-item {
  display: grid; grid-template-columns: 1fr auto; grid-template-areas: 'r1 btn' 'meta btn';
  align-items: center; gap: 2px 12px;
  padding: 10px 12px; margin-bottom: 6px;
  border: 1px solid var(--line); border-radius: 10px; background: #fff;
}
.ver-item.cur { background: #f6f8ff; border-color: #ccd6ff; }
.ver-row1 { grid-area: r1; display: flex; align-items: center; gap: 7px; }
.ver-when { font-size: 12.5px; color: var(--ink); font-weight: 600; }
/* 「当前内容」用徽章而不是整行变色：变色能看出「这行特殊」，
   但看不出特殊在哪，加个字才说得清 */
.ver-cur {
  font-size: 10.5px; line-height: 1; padding: 3px 6px; border-radius: 5px;
  background: #e8edff; color: #4a5fbf; font-weight: 600;
}
.ver-meta { grid-area: meta; font-size: 11.5px; color: var(--ink-3); }
.ver-item .btn { grid-area: btn; }
.modal-sm { width: 340px; }
.modal-sm h3 { margin-bottom: 10px; }
.tip-line { font-size: 14px; color: var(--ink-2); margin: 0 0 12px; line-height: 1.6; }
.err-line { font-size: 13px; color: var(--danger); margin: 8px 0 0; }

/* 轻提示 */
.toast {
  position: fixed; left: 50%; bottom: 40px; transform: translateX(-50%);
  z-index: 2000; padding: 10px 18px; border-radius: 9px; font-size: 14px;
  background: #2b3144; color: #fff; box-shadow: 0 10px 28px rgba(16, 20, 40, .26);
  max-width: 420px; text-align: center; pointer-events: none;
}
.toast.err { background: #c0392b; }
.toast.ok { background: #1f8a55; }
.toast-enter-active, .toast-leave-active { transition: opacity .18s, transform .18s; }
.toast-enter-from, .toast-leave-to { opacity: 0; transform: translateX(-50%) translateY(8px); }
.share-out { margin-top: 14px; padding-top: 14px; border-top: 1px dashed var(--line); }
.link-row { display: flex; gap: 8px; align-items: center; }
.link-row + .link-row { margin-top: 8px; }
/* 行首两字标签：「分享页」「直链」——不带标签的两条等长 URL 长得很像，
   分不清哪条是给人点的、哪条是给下载器的。 */
.link-tag { flex: 0 0 44px; font-size: 12.5px; color: var(--ink-2); }
.tip { font-size: 12.5px; margin: 8px 0 0; }
/* 二维码与第一句说明并排：竖向堆叠会把弹窗顶高，而二维码本身只是辅助。
   说明只占右侧一条，长句子换到下面通栏（见下方 .warn-tip），免得挤出孤字。 */
.qr-row { display: flex; gap: 12px; align-items: center; margin-top: 12px; }
.qr-img {
  width: 96px; height: 96px; flex-shrink: 0;
  border: 1px solid var(--line); border-radius: 8px; background: #fff;
}
.tip-inline { margin: 0; flex: 1; min-width: 0; line-height: 1.65; }
/* 提示「直链里带提取码明文」——用警示色而不是灰色，这句是提醒不是说明 */
.warn-tip { color: #b45309; }
.dt-mask { position: fixed; inset: 0; background: rgba(20,24,34,.28); display: flex;
  align-items: center; justify-content: center; z-index: 80; }
.dt-card { width: 460px; max-width: calc(100vw - 40px); background: #fff; border-radius: 14px;
  box-shadow: 0 18px 60px rgba(20,24,40,.18); padding: 18px 20px 16px; }
.dt-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.dt-title { font-size: 15px; font-weight: 600; color: #2b3242; overflow: hidden;
  text-overflow: ellipsis; white-space: nowrap; }
.dt-x { border: 0; background: transparent; font-size: 20px; line-height: 1; color: #a7adbb; cursor: pointer; }
.dt-x:hover { color: #5b6478; }
.dt-list { display: grid; grid-template-columns: 108px 1fr; gap: 8px 12px; margin: 14px 0 2px;
  font-size: 13px; }
.dt-list dt { color: #8b93a3; }
.dt-list dd { margin: 0; color: #333c4d; word-break: break-all; }
.dt-list .mono { font-family: ui-monospace, Consolas, monospace; font-size: 11.5px; color: #5b6478; }
.dt-loading, .dt-err { margin: 14px 0 2px; font-size: 13px; color: #8b93a3; }
.dt-err { color: #cf4f4f; }
</style>
