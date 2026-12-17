import sys,subprocess
from PIL import Image
R,V,F=sys.argv[1:4]
W,H,FPS,X=1920,1080,30,0.6
def load(p):return Image.open(p).convert('RGB')
cov=load(f'{R}/finema_landscape.png')
sh=[load(f'{R}/screenshots/{n}.png') for n in ['1_cinema','2_home','3_orbit','4_void','5_picture']]
caps=[Image.open(f'{V}/cap_{i}.png').convert('RGBA') for i in range(1,7)]
# (image, duration, caption, zoom from, zoom to, pan dx)
slides=[(cov,3.6,None,1.0,1.06,0)]+[(im,5.2,caps[i],1.02,1.12,(-1)**i*0.03) for i,im in enumerate(sh)]+[(cov,4.0,caps[5],1.06,1.0,0)]
starts=[];t=0
for s in slides: starts.append(t); t+=s[1]-X
total=30.0
def frame(i,lt):
    im,d,cap,z0,z1,dx=slides[i]; u=min(max(lt/d,0),1); u=u*u*(3-2*u)
    z=z0+(z1-z0)*u; w,h=im.size; cw,ch=w/z,h/z
    cx=min(max(w/2+dx*w*(u-.5),cw/2),w-cw/2); cy=h/2
    box=(cx-cw/2,cy-ch/2,cx+cw/2,cy+ch/2)
    f=im.resize((W,H),Image.BILINEAR,box=box)
    if cap:
        a=min(max((lt-0.5)/0.5,0),1)*min(max((d-lt)/0.4,0),1)
        if a>0:
            c=cap.copy(); c.putalpha(c.getchannel('A').point(lambda v:int(v*a)))
            f=f.convert('RGBA'); f.alpha_composite(c); f=f.convert('RGB')
    return f
p=subprocess.Popen([F,'-y','-loglevel','error','-f','rawvideo','-pix_fmt','rgb24','-s',f'{W}x{H}','-r',str(FPS),'-i','-',
  '-f','lavfi','-i','anullsrc=r=48000:cl=stereo','-shortest','-c:v','libx264','-preset','slow','-crf','16','-pix_fmt','yuv420p',
  '-profile:v','high','-movflags','+faststart','-c:a','aac','-b:a','128k',f'{V}/finema_trailer.mp4'],stdin=subprocess.PIPE)
for n in range(int(total*FPS)):
    t=n/FPS; act=[i for i,s in enumerate(starts) if s<=t<s+slides[i][1]]
    i=act[-1]; f=frame(i,t-starts[i])
    if len(act)>1:
        j=act[0]; a=(t-starts[i])/X
        f=Image.blend(frame(j,t-starts[j]),f,min(a,1))
    # fade in/out from black
    k=min(t/0.5,(total-t)/0.8,1)
    if k<1: f=Image.blend(Image.new('RGB',(W,H)),f,max(k,0))
    p.stdin.write(f.tobytes())
p.stdin.close(); p.wait(); print('done',p.returncode, 'slides end at', t)
