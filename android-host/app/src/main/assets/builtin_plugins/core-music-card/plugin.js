const { el, api } = ctx;
el.innerHTML = `
  <style>
    .mc-wrap{height:100%;display:flex;flex-direction:column;align-items:center;overflow:hidden;background:radial-gradient(ellipse 95% 57% at 58% 7%,var(--home-glow),transparent),linear-gradient(165deg,var(--home-shine),transparent 74%),var(--home-paper)}
    .mc-top{flex:0 1 48%;width:100%;display:flex;justify-content:center;align-items:center;min-height:68px;position:relative}
    .mc-lines{position:absolute;top:18%;left:0;width:100%;height:82%;color:var(--home-ink);opacity:.30;pointer-events:none}
    .mc-disc-box{position:relative;width:min(11vw,21vh,138px);height:min(11vw,21vh,138px);border-radius:50%;cursor:pointer;display:flex;align-items:center;justify-content:center;background:repeating-radial-gradient(circle,transparent 0 1.2px,#ffffff18 1.3px,#0a0d1850 2.1px),conic-gradient(from 14deg,#0f111c,#4a5264,#171824 25%,#11121c 44%,#515568 57%,#191b26 71%,#303241 88%,#0f111c);box-shadow:0 9px 15px #06102238,0 2px 4px #0003,inset 0 0 0 2px #101321}
    .mc-disc-img{width:51%;height:51%;object-fit:cover;border-radius:50%;background:var(--accent);box-shadow:0 0 0 3px #111420,0 0 0 4px #ffffff30}
    .mc-disc-img.cover{width:72%;height:72%}
    .mc-disc-img.spin{animation:mcSpin 16s linear infinite}
    @keyframes mcSpin{to{transform:rotate(360deg)}}
    .mc-meta{width:100%;padding:0 11px;text-align:center}
    .mc-title,.mc-artist,.mc-lrc{white-space:nowrap;text-overflow:ellipsis;overflow:hidden;max-width:100%}
    .mc-title{font-size:17px;font-weight:700;line-height:1.4}
    .mc-artist{font-size:12px;color:var(--text-sub);margin-top:3px}
    .mc-lyrics{flex:1;min-height:0;overflow:hidden;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:2px;padding:0 10px;width:100%;text-align:center;color:var(--text-sub);font-size:12px}
    .mc-lrc{flex-shrink:0;line-height:1.45;opacity:.62;transition:opacity .2s ease}
    .mc-lrc.active{font-size:13.5px;font-weight:700;color:var(--home-ink);opacity:1}
    .mc-lrc.empty{opacity:0;min-height:1.2em}
    .mc-hint{display:flex;align-items:center;gap:5px;color:var(--home-ink);font-weight:500;font-size:min(1.16vw,12.5px)}
    .mc-hint svg{width:15px;height:15px;color:var(--home-ink)}
    .mc-ctrl{display:flex;width:100%;align-items:center;justify-content:space-evenly;flex-shrink:0;padding:2px 5px 12px}
    .mc-btn{width:44px;height:44px;border:none;background:transparent;display:flex;align-items:center;justify-content:center;cursor:pointer;border-radius:50%;padding:0}
    #mc-play{background:var(--accent);box-shadow:0 5px 13px var(--home-glow);color:var(--home-on)}
    .mc-btn:active,.mc-disc-box:active{transform:scale(.94)}
    .mc-ic{height:24px;width:24px;object-fit:contain}
    .mc-ic-play{height:28px;width:28px;background:currentColor;-webkit-mask:center/contain no-repeat url(../icons/music_play.png)}
    .mc-ic-play.pause{-webkit-mask-image:url(../icons/music_pause.png)}
    .mc-ic-prev{transform:rotate(180deg)}
    body.dark .mc-ic{filter:brightness(0) invert(1)}
    @media(max-height:540px){.mc-top{flex-basis:39%}.mc-disc-box{width:15vh;height:15vh}.mc-ctrl{padding-bottom:5px}.mc-artist{margin:0}.mc-lyrics{font-size:11px}}
    @media(max-height:455px){.mc-top{min-height:0}.mc-disc-box{width:11vh;height:11vh}.mc-artist,.mc-hint{display:none}.mc-btn{height:35px;width:35px}}
  </style>
  <div class="mc-wrap">
    <div class="mc-top">
      <svg class="mc-lines" viewBox="0 0 210 120" preserveAspectRatio="none" fill="none" stroke="currentColor" stroke-width=".65" aria-hidden="true">
        ${Array.from({length:16},(_,i)=>`<path d="M-5 ${28+i*3} C58 ${21-i*2} 96 ${150-i*3} 157 ${65+i*2} S212 ${46+i*3} 228 62"/>`).join('')}
      </svg>
      <div class="mc-disc-box" id="mc-disc-box" title="打开酷狗音乐">
        <img class="mc-disc-img" id="mc-disc-img" src="" alt=""/>
      </div>
    </div>
    <div class="mc-meta">
      <div class="mc-title" id="mc-title">暂未播放</div>
      <div class="mc-artist" id="mc-artist">酷狗音乐车机版</div>
    </div>
    <div class="mc-lyrics" id="mc-lyrics"></div>
    <div class="mc-ctrl">
      <button class="mc-btn" id="mc-prev" aria-label="上一首"><img class="mc-ic mc-ic-prev" src="../icons/music_next.png" alt=""/></button>
      <button class="mc-btn" id="mc-play" aria-label="播放暂停"><span class="mc-ic-play" id="mc-play-ic"></span></button>
      <button class="mc-btn" id="mc-next" aria-label="下一首"><img class="mc-ic" src="../icons/music_next.png" alt=""/></button>
    </div>
  </div>
`;

const discBox = el.querySelector('#mc-disc-box');
const discImg = el.querySelector('#mc-disc-img');
const titleEl = el.querySelector('#mc-title');
const artistEl = el.querySelector('#mc-artist');
const lyricsEl = el.querySelector('#mc-lyrics');
const playIc = el.querySelector('#mc-play-ic');
let currentCoverDataUrl = '';
let isPlaying = false;

function refreshThemeIcons() {
  if (!currentCoverDataUrl) {
    discImg.src = api.theme.icon('music_logo.png');
  }
}

function renderState(s) {
  if (!s) return;
  const idle = !s.title || s.title === '等待播放音乐';
  titleEl.textContent = idle ? '暂未播放' : s.title;
  artistEl.textContent = s.artist || '酷狗音乐车机版';
  isPlaying = s.playing === true;
  playIc.classList.toggle('pause', isPlaying);
  discImg.classList.toggle('spin', isPlaying);

  const cover = s.cover || s.coverBase64 || '';
  discImg.classList.toggle('cover', cover.length > 16);
  if (cover.length > 16) {
    const url = (cover.indexOf('data:') === 0 || cover.indexOf('http://') === 0 || cover.indexOf('https://') === 0)
      ? cover : ('data:image/jpeg;base64,' + cover);
    if (url !== currentCoverDataUrl) discImg.src = currentCoverDataUrl = url;
  } else if (currentCoverDataUrl) {
    currentCoverDataUrl = '';
    discImg.src = api.theme.icon('music_logo.png');
  }

  const lrcCurr = s.lyricCurr ? String(s.lyricCurr).trim() : '';
  const lrcPrev = s.lyricPrev ? String(s.lyricPrev).trim() : '';
  const lrcNext = s.lyricNext ? String(s.lyricNext).trim() : '';
  if (lrcCurr) {
    const rows = [];
    if (lrcPrev) rows.push('<div class="mc-lrc">' + esc(lrcPrev) + '</div>');
    rows.push('<div class="mc-lrc active">' + esc(lrcCurr) + '</div>');
    if (lrcNext) rows.push('<div class="mc-lrc">' + esc(lrcNext) + '</div>');
    lyricsEl.innerHTML = rows.join('');
  } else if (s.lyric && s.lyric.trim() && s.lyric.indexOf('点按播放键或语音点歌') !== 0) {
    const lines = s.lyric.split(/\r?\n/).filter((x) => x.trim()).slice(0, 7);
    if (lines.length > 0) {
      const mid = Math.floor(lines.length / 2);
      lyricsEl.innerHTML = lines.map((line, i) => '<div class="mc-lrc' + (i === mid ? ' active' : '') + '">' + esc(line) + '</div>').join('');
    }
  } else {
    lyricsEl.innerHTML = !idle ? '<span>暂无歌词</span>' :
      '<span class="mc-hint"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M9 6a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0ZM5 11v1a7 7 0 0 0 14 0v-1M12 19v3"/></svg>试试说「播放每日推荐」</span>';
  }
}

discBox.onclick = () => {
  if(!api.system.openCategory('music')) api.toast('未检测到兼容音乐应用');
};
lyricsEl.onclick=()=>api.emit('ui.toggleAiChat',{});
el.querySelector('#mc-prev').onclick = () => api.music.control('prev');
el.querySelector('#mc-play').onclick = () => {
  api.music.control('play_pause');
  api.setTimeout(()=>renderState(api.music.state()),650);
};
el.querySelector('#mc-next').onclick = () => api.music.control('next');

refreshThemeIcons();
renderState(api.music.state());
function esc(v) {
  return String(v == null ? '' : v).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

return {
  onEvent(type, data) {
    if (type === 'music.state') renderState(data);
    if (type === 'clock.tick' && !isPlaying && data.now%3000<1000) renderState(api.music.state());
    if (type === 'theme.changed') refreshThemeIcons();
  }
};
