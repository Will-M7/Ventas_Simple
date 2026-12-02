import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';
const root = resolve(fileURLToPath(new URL('..', import.meta.url)));
const paths = execFileSync('git', ['ls-files', '--cached', '--others', '--exclude-standard', '-z'], {cwd:root}).toString().split('\0').filter(Boolean);
const invalid = paths.filter(path => {
  const parts=path.split('/'),name=parts.at(-1);
  if(parts.some(p=>['node_modules','dist','.next','out','build','.gradle','.kotlin','test-results','playwright-report','.test-data','.aws','.codex','.agents'].includes(p)))return true;
  if(/^\.env(?:\.|$)/.test(name)&&!name.endsWith('.env.example'))return true;
  if(/\.(?:db(?:-wal|-shm)?|log|dump|backup)$/.test(name))return true;
  if(parts.includes('uploads')&&name!=='.gitkeep')return true;
  return parts[0]==='backend'||parts[0]==='backend-rust';
});
if(invalid.length){console.error('Archivos operativos/legacy presentes en Git o sin ignorar:\n'+[...new Set(invalid)].join('\n'));process.exitCode=1;}else console.log(`OK: ${paths.length} rutas de Git revisadas; sin entornos reales, datos operativos, artefactos ni backends retirados.`);
