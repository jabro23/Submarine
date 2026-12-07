// Render the SVG icon set and both Android wallpapers with Node.js and sharp.
const fs = require('node:fs/promises');
const path = require('node:path');
const sharp = require('sharp');

const icons = {
  submarine: '<path d="M14 28c6-8 29-8 36 0s1 18-11 19H23c-12 0-17-12-9-19Z M18 24l-7-5H5v9h5m8 16-7 5H5v-9h5m14-17v-6h13v6m-9-6v-8c0-4 3-5 7-5h7v5h-7v8m20 12 5-4m-3 9h6m-8 5 5 4"/><circle cx="23" cy="35" r="3"/><circle cx="33" cy="35" r="3"/><circle cx="43" cy="35" r="3"/>',
  helm: '<circle cx="32" cy="32" r="20"/><circle cx="32" cy="32" r="5"/><path d="M32 6v21m0 10v21M6 32h21m10 0h21M14 14l14 14m8 8 14 14m0-36L36 28m-8 8L14 50"/><path stroke-width="4" d="M32 4v3m0 50v3M4 32h3m50 0h3m-9-19-2 2M15 49l-2 2m0-38 2 2m34 34 2 2"/>',
  anchor: '<circle cx="32" cy="11" r="6"/><path d="M32 17v39m-11-32h22M9 34c2 15 13 18 23 23 10-5 21-8 23-23M6 42l3-10 8 6m30 0 8-6 3 10"/>',
  lifebuoy: '<circle cx="32" cy="32" r="25"/><circle cx="32" cy="32" r="13"/><path d="m15 14 8 9m26-9-8 9m-26 27 8-9m26 9-8-9M9 23l10 4m36-4-10 4M9 41l10-4m36 4-10-4"/>',
  compass: '<circle cx="32" cy="32" r="21"/><path d="m32 4 5 23 23 5-23 5-5 23-5-23-23-5 23-5 5-23Z M18 18l9 9m10 10 9 9m0-28-9 9m-10 10-9 9"/>',
  goggles: '<path d="M9 23h39c13 0 15 21 3 25-8 3-13-3-18-9-1-2-4-2-5 0-5 6-10 12-18 9-12-4-10-25-1-25Zm3 5h35c8 0 10 13 3 16-6 2-10-4-14-9-3-4-9-4-12 0-4 5-8 11-13 9-7-3-6-16 1-16Zm14 20c2 9 9 9 12 0"/><circle cx="47" cy="13" r="2"/><circle cx="56" cy="7" r="3"/>',
  jellyfish: '<path d="M8 28C9 9 21 7 32 7s24 8 24 21c-1 6-6 8-11 2-3 6-9 6-13 0-3 6-9 6-13 0-4 6-10 6-11-2ZM16 33c8 11-10 12-6 23m18-22c5 10-7 13-6 23m15-23c-5 9 6 13 1 24m9-25c-3 10 9 9 5 20"/>',
  seahorse: '<path d="M25 14c-3 6-7 7-12 12l4 4c5-4 7-5 12-4-3 6-8 9-5 16 2 5 13 6 12 12-1 6-11 5-10-1 0-2 2-3 4-1m-6-36 4-7 5 3 5-4 3 6 6 2-2 6 5 5-4 5 3 7-5 3 1 6c2 12-9 17-17 13-5-2-9-10-4-14 3-3 7-2 9 0"/><circle cx="34" cy="18" r="1"/>',
  starfish: '<path d="m28 10 4-6 4 6 4 14 16 1c6 0 5 5 1 8l-13 9 4 16c1 4-4 5-7 3l-9-8-11 8c-3 2-7 1-6-3l5-16L7 33c-4-3-4-7 2-8l15-1Z"/><path stroke-dasharray=".1 4" d="m32 13 0 29m-19-11 19 5 19-5M20 53l12-15 11 15"/>',
  scallop: '<path d="M23 51 9 39c-7-6-5-15 0-18 1-5 5-7 9-7 3-5 8-5 11-4 3-3 7-3 10 0 4 0 7 1 9 5 5 0 8 3 9 8 6 5 4 12-1 16L42 51m-19 0c-6 2-5 8 2 8h14c7 0 8-6 2-8ZM9 21l17 30m-8-37 12 37m-1-41 4 41m6-41-3 41m12-36L39 51m18-28L42 51"/>',
  conch: '<path d="M12 52 6 59l11-2c16-2 29-10 36-26 4-8 7-18 3-21-5-5-17 3-20 8C23 17 10 29 10 46Zm3-17c8-1 15 4 17 14m-9-24c9 0 16 7 17 18m-5-26c10 2 13 10 13 17m-3-22c6 0 9 4 10 8m-43 25c7 0 10 4 10 7"/>',
  coral: '<path d="M32 58c0-19-4-27-15-33-6-3-12 1-12-4 0-4 6-5 10-2m13 24c-9-2-14 1-17-2-4-4 0-9 5-7m16 24c4-17 9-26 21-30 6-2 9-5 6-8-3-4-7 0-7 4M30 39c3-10 12-17 11-26-1-6-7-7-8-2-1 4 5 7 5 9m-12 7c-8-5-9-10-8-15 1-4 7-3 7 1 0 3-2 6-4 7m18 22c8-5 11 0 14-4m-8-11c1-5-1-10 2-13 5-5 9 1 5 5l-4 3"/>',
  kelp: '<path d="M25 58C10 45 9 31 16 18c-2 12 8 16 11 25m-2 15c-5-20 12-31 10-48 12 14-3 20-3 36m3 12c-1-14 13-17 16-30 4 17-9 22-12 30M10 58h43"/>',
  school: '<path d="M6 15c12 11 22 12 32 1C31 7 20 8 6 20m28 15c9 9 17 9 25 0-8-8-16-8-25 4M7 48c11 9 19 10 28 1-8-8-17-8-28 3m26-37v4m21 15v4m-24 10v4"/>',
  fish: '<path d="M13 30 4 22l3 12-3 11 10-8c11 10 32 10 45-4-10-12-30-16-46-3Zm11-8c7-8 15-8 22-4m-10 27-9 8m22-27c-4 4-4 10 0 15"/><circle cx="53" cy="31" r="1"/>',
  bubbles: '<circle cx="21" cy="30" r="11"/><circle cx="41" cy="11" r="7"/><circle cx="49" cy="36" r="8"/><circle cx="24" cy="54" r="5"/><path d="M16 28c0-2 1-3 3-4m28 11 1-2"/>',
  waves: '<path d="M5 18c8-9 17-9 27-3 12 7 20 6 27-3M5 33c8-9 17-9 27-3 12 7 20 6 27-3M5 48c8-9 17-9 27-3 12 7 20 6 27-3"/>',
  droplets: '<path d="M16 19c-4 6-9 12-9 18 0 12 18 12 18 0 0-6-5-12-9-18Zm24 19c-4 5-8 10-8 14 0 9 15 9 15 0 0-4-4-9-7-14Zm11-29c-3 4-7 8-7 12 0 8 13 8 13 0 0-4-3-8-6-12Z"/>',
  chest: '<path d="M7 28v-4c0-8 6-12 13-12h25c7 0 12 5 12 12v4Zm3 3v17c0 3 1 4 4 4h31l9-5V31m-9-17c-4 2-5 7-5 14m-20-14c-4 2-6 7-6 14m31 3v21M25 28v10h9V28"/>',
  divingTank: '<path d="M23 9h19v7H23Zm4 7v7m11-7v7m-17 0h12c9 0 14 6 14 13v13c0 8-4 11-10 11H22c-6 0-9-4-9-10V37c0-6 3-12 8-14Zm-8 15h26m-26 12h33"/><circle cx="47" cy="35" r="7"/><path d="m47 35 2-3"/>',
  binoculars: '<circle cx="18" cy="42" r="13"/><circle cx="46" cy="42" r="13"/><path d="M7 34l5-12c3-5 7-7 11-6 3 1 6 3 6 7h6c0-4 3-6 6-7 4-1 8 1 11 6l5 12m-27 4h4m-5 12h6m-22-9c0-3 2-5 5-5m23 5c0-3 2-5 5-5M15 18v-5c0-5 7-7 11-3l2 7m8 0 2-7c4-4 11-2 11 3v5"/>',
  lighthouse: '<path d="m22 13 10-9 10 9H22Zm4 0v9m12-9v9m-14 0h16v6H24Zm1 6-5 21m19-21 5 21M11 13l7 3m-9 9 8-3m29-6 7-3m-6 9 8 3M5 53c7 5 10 4 16 0 4-3 8-3 12 0 6 4 9 4 15 0 4-3 7-3 11 0M5 60c6 4 11 4 16 0 4-3 8-3 12 0 5 4 10 4 15 0 4-3 7-3 11 0"/>',
  buoy: '<path d="M31 8v22m0-21 15 6-15 5M17 49c2-12 7-19 14-19 8 0 13 8 16 19m-26-8h22M4 50c6 5 11 5 16 0 4-3 8-3 12 0 6 5 10 5 16 0 4-3 8-3 12 0M7 58c4 4 9 4 14 0 4-3 8-3 12 0 6 4 10 4 15 0 4-3 8-3 11 0"/>',
  map: '<path d="M5 17 22 10l20 7 17-7v38l-17 7-20-7-17 7Zm17-7v38m20-31v38m5-24 7 7m0-7-7 7"/><path stroke-dasharray="2 4" d="M10 44c3-11 5-15 12-14 7 1 8 11 14 13 5 2 8-3 10-4"/>',
  sonar: '<circle cx="32" cy="32" r="25"/><circle cx="32" cy="32" r="16"/><circle cx="32" cy="32" r="8"/><path d="M32 7v8m0 34v8M7 32h9m32 0h9M32 32 49 14"/><circle cx="42" cy="36" r="1.5"/><circle cx="25" cy="18" r="1"/>'
};

const svg = (width, height, viewBox, body) =>
  `<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" viewBox="${viewBox}">${body}</svg>\n`;
const ink = (body, color, width = 2.4) =>
  `<g fill="none" stroke="${color}" stroke-width="${width}" stroke-linecap="round" stroke-linejoin="round">${body}</g>`;

function wallpaper(width, height, horizontal, maskOnly = false) {
  const W = horizontal ? 920 : 414;
  const H = horizontal ? 414 : 920;
  let seed = horizontal ? 20848 : 95017;
  const random = () => {
    seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
    return seed / 0x100000000;
  };
  const names = Object.keys(icons);
  const placed = [];
  function scatter(min, max, count, padding, render) {
    for (let attempt = 0, accepted = 0; attempt < 11000 && accepted < count; attempt++) {
      const size = min + random() * (max - min);
      const x = random() * W;
      const y = random() * H;
      const radius = size * .49 + padding;
      if (placed.some(p => (p.x - x) ** 2 + (p.y - y) ** 2 < (p.radius + radius) ** 2)) continue;
      placed.push({ x, y, radius });
      render(x, y, size, accepted++);
    }
  }
  const f = n => Number(n.toFixed(2));
  const stamps = [];
  const defs = names.map(name => `<g id="${name}">${icons[name]}</g>`).join('');
  const addIcon = (x, y, size, index) => {
    const name = names[index % names.length];
    const tilt = f((random() - .5) * 64);
    const opacity = f(.36 + random() * .52);
    stamps.push(`<use href="#${name}" transform="translate(${f(x)} ${f(y)}) rotate(${tilt}) scale(${f(size / 64)}) translate(-32 -32)" opacity="${opacity}"/>`);
  };
  scatter(43, 76, 80, 2.5, addIcon);
  scatter(23, 41, 118, 1.8, (x, y, size, index) => addIcon(x, y, size, index + 9));
  scatter(5, 16, 170, 1.5, (x, y, size, index) => {
    const strokes = index % 4;
    const a = f(size * .29);
    const detail = strokes === 0 ? `<circle r="${a}"/>`
      : strokes === 1 ? `<path d="M${-a} 0q${a} ${-a} ${a} 0t${a} 0"/>`
      : strokes === 2 ? `<path d="M${-a} 0h${a * 2}M0 ${-a}v${a * 2}"/>`
      : `<circle r="${f(a * .55)}" fill="white"/>`;
    stamps.push(`<g transform="translate(${f(x)} ${f(y)})" opacity="${f(.28 + random() * .48)}">${detail}</g>`);
  });
  if (maskOnly) return svg(width, height, `0 0 ${W} ${H}`, `<defs>${defs}</defs>${ink(stamps.join(''), 'white', 1.9)}`);
  return svg(width, height, `0 0 ${W} ${H}`, `<defs>${defs}
    <linearGradient id="tide" x1="0%" y1="8%" x2="95%" y2="100%">
      <stop stop-color="#184b69"/><stop offset=".26" stop-color="#236e87"/>
      <stop offset=".63" stop-color="#22828e"/><stop offset="1" stop-color="#2a9682"/>
    </linearGradient>
    <mask id="drawing" maskUnits="userSpaceOnUse" x="0" y="0" width="${W}" height="${H}">
      ${ink(stamps.join(''), 'white', 1.9)}
    </mask>
    </defs><rect width="${W}" height="${H}" fill="#000"/>
    <rect width="${W}" height="${H}" fill="url(#tide)" mask="url(#drawing)"/>`);
}

async function main() {
  const root = path.resolve(__dirname, '..');
  const designs = path.join(root, 'design', 'ocean-wallpaper');
  const drawables = path.join(root, 'app', 'src', 'main', 'res', 'drawable-nodpi');
  await Promise.all([fs.mkdir(path.join(designs, 'icons'), { recursive: true }), fs.mkdir(drawables, { recursive: true })]);
  await Promise.all(Object.entries(icons).map(([name, body]) =>
    fs.writeFile(path.join(designs, 'icons', `${name}.svg`), svg(64, 64, '0 0 64 64', ink(body, '#36d7d0')))));
  for (const [orientation, width, height] of [['portrait', 1440, 3200], ['landscape', 3200, 1440]]) {
    const source = wallpaper(width, height, orientation === 'landscape');
    await fs.writeFile(path.join(designs, `ocean-${orientation}.svg`), source);
    const mask = wallpaper(width, height, orientation === 'landscape', true);
    await sharp(Buffer.from(mask)).webp({ lossless: true, effort: 5 })
      .toFile(path.join(drawables, `ocean_wallpaper_${orientation}.webp`));
  }
}

main().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
