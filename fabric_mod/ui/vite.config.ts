import {defineConfig,searchForWorkspaceRoot} from 'vite';
import tailwindcss from '@tailwindcss/vite';
import {fileURLToPath} from 'node:url';
const assets=fileURLToPath(new URL('../../assets/',import.meta.url));
// Production media is packaged by Gradle. In dev, serve those same assets via Vite's static-file middleware (including Range requests).
export default defineConfig({plugins:[tailwindcss(),{name:'luminants-dev-media',apply:'serve',configureServer(server){server.middlewares.use((req,_res,next)=>{const url=req.url??'';if(/^\/media\/lobby_bg(?:_poster\.jpg|\.webm)(?:\?|$)/.test(url))req.url='/@fs/'+assets+url.slice('/media/'.length);next();});}}],server:{fs:{allow:[searchForWorkspaceRoot(process.cwd()),assets]}},base:'./',resolve:{dedupe:['react','react-dom']},build:{target:'chrome110'}});
