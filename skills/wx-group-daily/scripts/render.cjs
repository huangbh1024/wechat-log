// node render.cjs [daily.json] [output-directory]
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { chromium } = require('playwright-core');

function browserPath() {
  if (process.env.CHROME_PATH) return process.env.CHROME_PATH;
  const cache = process.env.PLAYWRIGHT_BROWSERS_PATH ||
    path.join(os.homedir(),'Library/Caches/ms-playwright');
  const shells = process.platform==='darwin' && fs.existsSync(cache) ?
    fs.readdirSync(cache).filter(f=>/^chromium_headless_shell-\d+$/.test(f))
      .sort((a,b)=>b.localeCompare(a,'en',{numeric:true}))
      .map(f=>path.join(cache,f,'chrome-headless-shell-mac-'+(process.arch==='arm64'?'arm64':'x64'),'chrome-headless-shell')) : [];
  return [...shells,chromium.executablePath(),'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    '/usr/bin/google-chrome','/usr/bin/chromium','C:/Program Files/Google/Chrome/Application/chrome.exe'].find(p=>fs.existsSync(p));
}

function embed(data,dir) {
  const files = new Map();
  function image(ref) {
    if (typeof ref !== 'string') return ref;
    if (files.has(ref)) return files.get(ref);
    const file = fs.realpathSync(path.resolve(dir,ref));
    if (!file.startsWith(fs.realpathSync(dir)+path.sep)) throw Error('插画文件应位于稿件目录内');
    const ext = path.extname(file).slice(1).toLowerCase().replace(/^jpg$/,'jpeg');
    if (!['png','jpeg','webp'].includes(ext)) throw Error('图片应为本地 PNG、JPEG 或 WebP 文件');
    const url = 'data:image/'+ext+';base64,'+fs.readFileSync(file).toString('base64');
    files.set(ref,url);
    return url;
  }
  const refs = [data.cover,...data.topics.flatMap(t=>t.blocks.map(b=>b.art))];
  if (refs.some(Number.isInteger)) data.sheet = image(data.sheet);
  else delete data.sheet;
  data.cover = image(data.cover);
  for (const topic of data.topics) for (const b of topic.blocks)
    if (b.art) b.art = image(b.art);
  const json = JSON.stringify(data).replaceAll('<','\\u003c');
  const template = fs.readFileSync(path.join(__dirname,'../assets/template.html'),'utf8');
  return template.replace(/(<script id="issue" type="application\/json">)[\s\S]*?(<\/script>)/,
    (_,start,end)=>start+json+end);
}

async function main(){
  const file = path.resolve(process.argv[2] || 'daily.json');
  const out = path.resolve(process.argv[3] || 'outputs');
  const data = JSON.parse(fs.readFileSync(file,'utf8').replace(/^\uFEFF/,''));
  if (!/^\d{4}-\d{2}-\d{2}$/.test(data.date)) throw Error('日期格式应为 YYYY-MM-DD');
  const html = embed(data,path.dirname(file));
  const executablePath = browserPath();
  if (!executablePath) throw Error('请安装 Chrome 或运行 npx playwright-core install chromium');
  const browser = await chromium.launch({executablePath,headless:true});
  try {
    const page = await browser.newPage({viewport:{width:1080,height:800},deviceScaleFactor:1});
    await page.route('**/*',route=>route.abort());
    await page.setContent(html);
    const height = await page.evaluate(async ()=>{
      if(!window.ready) throw Error('模板未启动');
      await window.ready;
      if(document.documentElement.scrollWidth>1080) throw Error('正文超过版心，请检查长字符串或标题');
      return document.documentElement.scrollHeight;
    });
    const png = await page.screenshot({fullPage:true,type:'png'});
    if (png.readUInt32BE(16)!==1080 || png.readUInt32BE(20)!==height) throw Error('长图尺寸异常');
    fs.mkdirSync(out,{recursive:true});
    const base=path.join(out,'群聊日报-'+data.date);
    let dest=base;
    for (let v=2;fs.existsSync(dest+'.html')||fs.existsSync(dest+'.png');v++) dest=base+'-v'+v;
    fs.writeFileSync(dest+'.html',html);
    fs.writeFileSync(dest+'.png',png);
    console.log(dest+'  ·  1080 × '+height+'  ·  HTML + PNG');
  } finally { await browser.close(); }
}
main().catch(err=>{console.error(err.message);process.exitCode=1;});
