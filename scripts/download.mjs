import { createWriteStream } from 'node:fs';
import { stat } from 'node:fs/promises';
import { Readable, Transform } from 'node:stream';
import { pipeline } from 'node:stream/promises';
const [url,path] = process.argv.slice(2);
if (!url?.startsWith('https://') || !path) throw new Error('HTTPS URL and output path required');
for (let attempt=1; attempt<=5; attempt++) {
  const offset = await stat(path).then(s=>s.size).catch(()=>0);
  const controller = new AbortController();
  let timer = setTimeout(()=>controller.abort(),45000);
  try {
    const response = await fetch(url,{headers: offset ? {Range:`bytes=${offset}-`} : {},signal:controller.signal});
    if(response.status===416 && response.headers.get('content-range')===`bytes */${offset}`) break;
    if(!response.ok) throw new Error(`HTTP ${response.status}`);
    const append = offset > 0 && response.status === 206;
    if(append && !response.headers.get('content-range')?.startsWith(`bytes ${offset}-`)) throw new Error('Unexpected range');
    const progress = new Transform({transform(chunk,encoding,callback){clearTimeout(timer);timer=setTimeout(()=>controller.abort(),45000);callback(null,chunk)}});
    await pipeline(Readable.fromWeb(response.body),progress,createWriteStream(path,{flags:append?'a':'w'}));
    break;
  } catch(error) {
    if(attempt===5) throw error;
    process.stdout.write(`Resuming download after interruption (${attempt}/5).\n`);
  } finally { clearTimeout(timer); }
}
