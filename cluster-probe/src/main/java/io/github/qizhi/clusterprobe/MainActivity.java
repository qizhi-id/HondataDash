package io.github.qizhi.clusterprobe;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.hardware.display.DisplayManager;
import android.os.*;
import android.util.DisplayMetrics;
import android.view.Display;
import android.graphics.Point;
import android.widget.*;
import java.io.*;
import java.nio.charset.Charset;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import java.util.zip.*;

public class MainActivity extends Activity {
    private TextView status; private CheckBox root, apks;
    private final Handler ui=new Handler();
    private final Runnable refresh=new Runnable(){public void run(){
        status.setText(Probe.state+"\n"+(Probe.running?"正在后台采集；可切换至达芬奇或 CarPlay。":"完成后使用导出按钮保存 ZIP。"));
        ui.postDelayed(this,1000);
    }};
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView scroll=new ScrollView(this); LinearLayout l=new LinearLayout(this);
        l.setOrientation(1); l.setPadding(16,12,16,12); scroll.addView(l); setContentView(scroll);
        TextView title=new TextView(this); title.setText("HondataDash ClusterProbe R02"); title.setTextSize(23); l.addView(title);
        TextView help=new TextView(this); help.setText("仅停车状态操作。一次启动后依次停留约60秒：原厂导航页 → 达芬奇动态仪表 → CarPlay＋达芬奇 → CarPlay＋原厂仪表。每段可通过通知栏标记。最终返回此处结束并导出。不会渲染、发送CAN或修改系统。"); l.addView(help);
        root=new CheckBox(this); root.setText("可选：使用已有 Root 读取厂商显示/窗口/服务信息"); l.addView(root);
        apks=new CheckBox(this); apks.setText("可选：复制匹配的厂商、仪表和 CarPlay APK（最多120 MiB）"); l.addView(apks);
        button(l,"开始一次完整采集",v->{
            if(Probe.running)return;
            new AlertDialog.Builder(this).setMessage("开始后后台采集最长10分钟。只在停车状态切换页面。系统日志和APK可能含厂商内部信息，请审查ZIP后再分享。Root仅在已安装并授权时使用。").setNegativeButton("取消",null).setPositiveButton("开始",(d,w)->{
                Intent i=new Intent(this,Probe.class).setAction("start").putExtra("root",root.isChecked()).putExtra("apks",apks.isChecked());
                if(Build.VERSION.SDK_INT>=26)startForegroundService(i);else startService(i);
            }).show();
        });
        button(l,"标记当前状态（不停止采集）",v->{
            if(!Probe.running)return;
            String[] stages={"原厂导航","达芬奇动态仪表","CarPlay＋达芬奇","CarPlay＋原厂仪表","其他"};
            new AlertDialog.Builder(this).setItems(stages,(d,w)->startService(new Intent(this,Probe.class).setAction("mark").putExtra("marker",stages[w]))).show();
        });
        button(l,"结束采集",v->{if(Probe.running)startService(new Intent(this,Probe.class).setAction("stop"));});
        button(l,"导出最近一次完成的 ZIP",v->{
            File f=new File(getFilesDir(),"last-complete.zip");
            if(Probe.running||!f.isFile()){Toast.makeText(this,"请先结束采集并等待报告生成",Toast.LENGTH_LONG).show();return;}
            if(Build.VERSION.SDK_INT<19){exportDownloads();return;}
            Intent i=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip").putExtra(Intent.EXTRA_TITLE,"ClusterProbe-R02-"+System.currentTimeMillis()+".zip");
            try{startActivityForResult(i,10);}catch(Exception e){exportDownloads();}
        });
        button(l,"直接保存至 Download 文件夹（备用）",v->exportDownloads());
        status=new TextView(this); l.addView(status); ui.post(refresh);
    }
    private void button(LinearLayout l,String name,android.view.View.OnClickListener cb){Button b=new Button(this);b.setText(name);b.setOnClickListener(cb);l.addView(b);}
    @Override protected void onDestroy(){ui.removeCallbacks(refresh);super.onDestroy();}
    @Override protected void onActivityResult(int req,int result,Intent data){
        super.onActivityResult(req,result,data);if(req!=10||result!=RESULT_OK||data==null||data.getData()==null)return;
        final android.net.Uri uri=data.getData();
        new Thread(()->{try(InputStream in=new FileInputStream(new File(getFilesDir(),"last-complete.zip"));OutputStream out=getContentResolver().openOutputStream(uri)){
            if(out==null)throw new IOException("null output");copy(in,out,Long.MAX_VALUE);
            runOnUiThread(()->Toast.makeText(this,"ZIP 已保存",Toast.LENGTH_LONG).show());
        }catch(Exception e){runOnUiThread(()->Toast.makeText(this,"导出失败："+e,Toast.LENGTH_LONG).show());}}).start();
    }
    private void exportDownloads(){
        File src=new File(getFilesDir(),"last-complete.zip");
        if(Probe.running||!src.isFile()){Toast.makeText(this,"请先结束采集",Toast.LENGTH_LONG).show();return;}
        if(Build.VERSION.SDK_INT>=29){Toast.makeText(this,"请使用系统文件保存器",Toast.LENGTH_LONG).show();return;}
        if(Build.VERSION.SDK_INT>=23&&checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},20);return;
        }
        new Thread(()->{try{
            File folder=Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);folder.mkdirs();
            File dst=new File(folder,"ClusterProbe-R02-"+System.currentTimeMillis()+".zip");
            try(InputStream in=new FileInputStream(src);OutputStream out=new FileOutputStream(dst)){copy(in,out,Long.MAX_VALUE);}
            runOnUiThread(()->new AlertDialog.Builder(this).setTitle("保存成功").setMessage(dst.getAbsolutePath()).setPositiveButton("确定",null).show());
        }catch(Exception e){runOnUiThread(()->Toast.makeText(this,"备用导出失败："+e,Toast.LENGTH_LONG).show());}}).start();
    }
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] grants){
        super.onRequestPermissionsResult(r,p,grants);if(r==20&&grants.length>0&&grants[0]==PackageManager.PERMISSION_GRANTED)exportDownloads();
    }
    private static long copy(InputStream in,OutputStream out,long max)throws IOException{
        byte[] b=new byte[32768];long total=0;int n;
        while((n=in.read(b))!=-1){if(total+n>max)throw new IOException("size limit");out.write(b,0,n);total+=n;}return total;
    }

    public static class Probe extends Service implements DisplayManager.DisplayListener {
        static volatile boolean running=false; static volatile String state="尚未开始";
        private ScheduledExecutorService exec; private File dir; private DisplayManager dm;
        private boolean useRoot,copyApks; private volatile boolean finishing; private long lastDisplayEvent; private long begin; private int seq,stage;
        private static final Pattern CANDIDATE=Pattern.compile("honda|caska|davinci|da.vinci|达芬奇|carplay|car.play|cluster|instrument|navigation|autohack|hondahack|仪表|卡仕达|andromeda|hondatadash|lvds|carservice|car.service|canbus|can.bus|autokit|zlink|tlink|automotive|mirrorlink|androidauto|carlink|easyconnect|car.link|da.fen.qi|dfq",Pattern.CASE_INSENSITIVE);
        private static final String FILTER="grep -iE 'display|cluster|instrument|hdmi|lvds|carplay|davinci|honda|caska|presentation|navigation|surfaceflinger' | head -n 400";
        @Override public IBinder onBind(Intent i){return null;}
        @Override public int onStartCommand(Intent i,int flags,int id){
            String a=i==null?"":i.getAction();
            if("start".equals(a)&&!running){
                running=true;finishing=false;seq=0;stage=0;begin=SystemClock.elapsedRealtime();
                state="初始化";copyApks=i.getBooleanExtra("apks",false);boolean wantRoot=i.getBooleanExtra("root",false);
                notification();exec=Executors.newSingleThreadScheduledExecutor();
                dm=(DisplayManager)getSystemService(DISPLAY_SERVICE);
                dm.registerDisplayListener(this,new Handler(Looper.getMainLooper()));
                exec.execute(()->init(wantRoot));
                exec.scheduleWithFixedDelay(()->{if(!finishing){snapshot("periodic",seq%3==0);if(SystemClock.elapsedRealtime()-begin>=600000)finish();}},10,15,TimeUnit.SECONDS);
            } else if("mark".equals(a)&&running&&!finishing){
                String label=i.getStringExtra("marker"); if(label==null)label="notification-stage-"+(++stage);
                final String s=label;exec.execute(()->{event("marker "+s);snapshot(s,true);});
            } else if("stop".equals(a)&&running&&!finishing){finish();}
            return START_NOT_STICKY;
        }
        private void notification(){
            NotificationManager nm=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
            if(Build.VERSION.SDK_INT>=26)nm.createNotificationChannel(new NotificationChannel("probe","ClusterProbe",NotificationManager.IMPORTANCE_LOW));
            Notification.Builder n=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,"probe"):new Notification.Builder(this);
            PendingIntent open=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
            PendingIntent mark=PendingIntent.getService(this,2,new Intent(this,Probe.class).setAction("mark"),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
            PendingIntent stop=PendingIntent.getService(this,3,new Intent(this,Probe.class).setAction("stop"),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
            n.setSmallIcon(android.R.drawable.ic_menu_info_details).setContentTitle("ClusterProbe 后台采集").setContentText("停车操作；切换显示页面后可标记").setOngoing(true).setContentIntent(open).addAction(android.R.drawable.ic_menu_edit,"下一阶段",mark).addAction(android.R.drawable.ic_menu_close_clear_cancel,"结束",stop);
            startForeground(108,n.build());
        }
        private void init(boolean wantRoot){
            try{
                dir=new File(getFilesDir(),"session-"+System.currentTimeMillis());if(!dir.mkdirs())throw new IOException("mkdir failed");
                write("README.txt","R02 diagnostic only. No CAN, no display ownership, no ECU access. Wall timestamps + elapsed ms. Permission failures are evidence, not absence. No network permission.\n");
                event("start");
                String[] props={"ro.product.manufacturer","ro.product.brand","ro.product.model","ro.product.device","ro.product.board","ro.board.platform","ro.hardware","ro.build.version.release","ro.build.version.sdk","ro.build.version.incremental","ro.build.display.id","ro.build.fingerprint","ro.build.type","ro.build.tags","ro.product.cpu.abi","ro.product.cpu.abilist","ro.boot.hardware"};
                StringBuilder hw=new StringBuilder("SDK="+Build.VERSION.SDK_INT+"\nABIs="+(Build.VERSION.SDK_INT>=21?Arrays.toString(Build.SUPPORTED_ABIS):Build.CPU_ABI+","+Build.CPU_ABI2)+"\n");
                ActivityManager.MemoryInfo mi=new ActivityManager.MemoryInfo();((ActivityManager)getSystemService(ACTIVITY_SERVICE)).getMemoryInfo(mi);hw.append("RAM=").append(mi.totalMem).append("\n");
                for(String p:props)hw.append(p).append('=').append(command("getprop "+p,false,1500));
                write("hardware.txt",hw.toString());
                useRoot=wantRoot&&command("id",true,10000).contains("uid=0");
                event("root requested="+wantRoot+" granted="+useRoot);
                snapshot("initial",true);inventory();
                capture("services","service list");capture("packages_system","pm list packages -s -f");
                capture("display_sysfs","ls -l /sys/class/drm /sys/class/graphics /dev/graphics /sys/class/switch");
                capture("cpu","cat /proc/cpuinfo | grep -ivE 'serial|hardware id'");
                capture("memory","cat /proc/meminfo");
                capture("vendor_framework","ls -l /system/framework /vendor/framework /system/lib/hw /vendor/lib/hw");
                capture("display_properties","getprop | grep -iE 'display|hdmi|lvds|surfaceflinger|graphics|carplay|cluster|lcd' | grep -ivE 'serial|password|token|macaddr'");
                capture("surface_displays","dumpsys SurfaceFlinger --display-id");
                state="采集中：静态信息完成";
            }catch(Exception e){event("init error "+e);state="初始化有错误："+e;}
        }
        private void inventory(){
            PackageManager pm=getPackageManager();StringBuilder all=new StringBuilder();long left=120L*1024*1024;
            for(PackageInfo p:pm.getInstalledPackages(PackageManager.GET_ACTIVITIES|PackageManager.GET_SERVICES|PackageManager.GET_RECEIVERS|PackageManager.GET_PROVIDERS|PackageManager.GET_PERMISSIONS)){
                try{
                    ApplicationInfo ai=p.applicationInfo;if(ai==null)continue;
                    String name=p.packageName,label=String.valueOf(pm.getApplicationLabel(ai));boolean sys=(ai.flags&ApplicationInfo.FLAG_SYSTEM)!=0;
                    all.append(name).append(" | ").append(p.versionName).append(" | system=").append(sys).append("\n");
                    if(!CANDIDATE.matcher(name+" "+label).find())continue;
                    StringBuilder s=new StringBuilder(name+"\nlabel="+label+"\nversion="+p.versionName+"\nsource="+ai.sourceDir+"\nflags="+ai.flags+"\nrequestedPermissions="+Arrays.toString(p.requestedPermissions)+"\n");
                    if(p.activities!=null)for(ActivityInfo x:p.activities)s.append("activity ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(p.services!=null)for(ServiceInfo x:p.services)s.append("service ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(p.receivers!=null)for(ActivityInfo x:p.receivers)s.append("receiver ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(p.providers!=null)for(ProviderInfo x:p.providers)s.append("provider ").append(x.name).append(" authority=").append(x.authority).append(" exported=").append(x.exported).append("\n");
                    write("packages/"+name+".txt",s.toString());
                    if(copyApks&&!name.equals(getPackageName())){
                        ArrayList<String> paths=new ArrayList<>();paths.add(ai.sourceDir);if(Build.VERSION.SDK_INT>=21&&ai.splitSourceDirs!=null)paths.addAll(Arrays.asList(ai.splitSourceDirs));
                        for(int idx=0;idx<paths.size();idx++){
                            File src=new File(paths.get(idx));File dst=new File(dir,"apks/"+name+"/"+idx+".apk");
                            if(!src.isFile()||!src.canRead()||src.length()>left){event("APK skipped "+name+" (unreadable or cap)");continue;}
                            dst.getParentFile().mkdirs();try(InputStream in=new FileInputStream(src);OutputStream out=new FileOutputStream(dst)){left-=copy(in,out,left);event("APK exported "+name+" index="+idx);}catch(Exception e){dst.delete();event("APK copy failed "+name+" "+e);}
                        }
                    }
                }catch(Exception e){event("package error "+e);}
            }
            write("packages_inventory.txt",all.toString());
        }
        private void snapshot(String tag,boolean deep){
            if(dir==null)return;
            int n=++seq;String prefix=String.format(Locale.US,"snapshots/%04d-",n);
            try{
                StringBuilder b=new StringBuilder("wall="+System.currentTimeMillis()+" elapsed="+SystemClock.elapsedRealtime()+" marker="+tag+"\n");
                Set<Integer> presentation=new HashSet<>();for(Display d:dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION))presentation.add(d.getDisplayId());
                for(Display d:dm.getDisplays()){
                    Point size=new Point(),real=new Point();d.getSize(size);d.getRealSize(real);DisplayMetrics metrics=new DisplayMetrics();d.getRealMetrics(metrics);
                    b.append("id=").append(d.getDisplayId()).append(" name=").append(d.getName()).append(" valid=").append(d.isValid()).append(" flags=").append(d.getFlags()).append(" presentation=").append(presentation.contains(d.getDisplayId())).append(" size=").append(size).append(" real=").append(real).append(" density=").append(metrics.densityDpi).append(" hz=").append(d.getRefreshRate()).append(" rotation=").append(d.getRotation());
                    if(Build.VERSION.SDK_INT>=20)b.append(" state=").append(d.getState());if(Build.VERSION.SDK_INT>=23){b.append(" mode=").append(d.getMode());for(Display.Mode m:d.getSupportedModes())b.append(" supported=").append(m);}
                    b.append("\n");
                }
                write(prefix+"display.txt",b.toString());event("snapshot "+n+" "+tag);
                if(deep){
                    write(prefix+"dumpsys-display.txt",command("dumpsys display",useRoot,5000));
                    write(prefix+"window-filtered.txt",filtered(command("dumpsys window windows",useRoot,5000)));
                    write(prefix+"activity-filtered.txt",filtered(command("dumpsys activity activities",useRoot,5000)));
                    // Whitelisted Android display-service tags only, plus keyword counts; no full logcat.
                    write(prefix+"system-display-log.txt",command("logcat -d -t 1600 -v brief DisplayManagerService:V LocalDisplayAdapter:V OverlayDisplayAdapter:V VirtualDisplayAdapter:V SurfaceFlinger:V HDMIControlService:V HdmiControlService:V '*:S'",useRoot,5000));
                    write(prefix+"log-counts.txt",command("logcat -d -t 800 -v brief | grep -ioE 'DisplayManager|SurfaceFlinger|WindowManager|HDMI|LVDS|Cluster|CarPlay|Davinci' | sort | uniq -c",useRoot,5000));
                }
                state="采集中：已完成 "+n+" 组快照";
            }catch(Exception e){event("snapshot failed "+e);}
        }
        private String filtered(String raw){StringBuilder out=new StringBuilder();int n=0;for(String line:raw.split("\\n")){if(line.startsWith("exit=")||line.startsWith("ERROR")||Pattern.compile("display|cluster|instrument|hdmi|lvds|carplay|davinci|honda|caska|presentation|navigation|surfaceflinger|permission denial|not found",Pattern.CASE_INSENSITIVE).matcher(line).find()){out.append(line).append('\n');if(++n>=400)break;}}return out.toString();}
        private void capture(String name,String cmd){write(name+".txt",command(cmd,useRoot,5000));}
        private String command(String cmd,boolean privileged,long timeout){
            final ByteArrayOutputStream bytes=new ByteArrayOutputStream();java.lang.Process p=null;
            try{
                p=new ProcessBuilder(privileged?new String[]{"su","-c",cmd}:new String[]{"/system/bin/sh","-c",cmd}).redirectErrorStream(true).start();
                final java.lang.Process child=p;Thread reader=new Thread(()->{try(InputStream in=child.getInputStream()){byte[] a=new byte[4096];int k;while((k=in.read(a))!=-1){int keep=Math.min(k,512*1024-bytes.size());if(keep>0)bytes.write(a,0,keep);}}catch(IOException ignored){}});reader.setDaemon(true);reader.start();
                long end=SystemClock.elapsedRealtime()+timeout;Integer code=null;
                while(SystemClock.elapsedRealtime()<end){try{code=p.exitValue();break;}catch(IllegalThreadStateException x){Thread.sleep(50);}}
                if(code==null)p.destroy();reader.join(300);
                return "exit="+(code==null?"TIMEOUT":code)+"\n"+new String(bytes.toByteArray(),Charset.forName("UTF-8"))+"\n";
            }catch(Exception e){return "ERROR "+e+"\n";}finally{if(p!=null)p.destroy();}
        }
        private void write(String path,String text){
            if(dir==null)return;File f=new File(dir,path);f.getParentFile().mkdirs();
            try(FileOutputStream out=new FileOutputStream(f)){out.write(text.getBytes(Charset.forName("UTF-8")));}
            catch(IOException e){state="写入错误："+e;}
        }
        private void event(String message){
            if(dir==null)return;try(FileOutputStream out=new FileOutputStream(new File(dir,"timeline.txt"),true)){out.write((System.currentTimeMillis()+" "+SystemClock.elapsedRealtime()+" "+message+"\n").getBytes(Charset.forName("UTF-8")));}catch(IOException ignored){}
        }
        private void change(String kind,int id){long now=SystemClock.elapsedRealtime();if("display-changed".equals(kind)&&now-lastDisplayEvent<1500)return;lastDisplayEvent=now;if(running&&!finishing&&exec!=null)try{exec.execute(()->{event(kind+" "+id);snapshot(kind+"-"+id,false);});}catch(RejectedExecutionException ignored){}}
        @Override public void onDisplayAdded(int id){change("display-added",id);}
        @Override public void onDisplayRemoved(int id){change("display-removed",id);}
        @Override public void onDisplayChanged(int id){change("display-changed",id);}
        private synchronized void finish(){
            if(finishing)return;finishing=true;state="整理诊断ZIP";
            exec.execute(()->{
                try{
                    snapshot("final",true);event("complete");File tmp=new File(getFilesDir(),"last-complete.tmp");
                    try(ZipOutputStream zip=new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))){addZip(dir,dir,zip);}
                    File dest=new File(getFilesDir(),"last-complete.zip");if(!tmp.renameTo(dest))throw new IOException("rename failed");
                    state="采集完成：可导出ZIP ("+(dest.length()/1024)+" KiB)";
                }catch(Exception e){state="整理失败："+e;}
                finally{running=false;stopForeground(true);stopSelf();exec.shutdown();}
            });
        }
        private void addZip(File root,File f,ZipOutputStream z)throws IOException{
            if(f==null)throw new IOException("no session");if(f.isDirectory()){File[] a=f.listFiles();if(a!=null)for(File child:a)addZip(root,child,z);return;}
            String path=root.toURI().relativize(f.toURI()).getPath();z.putNextEntry(new ZipEntry(path));try(InputStream in=new FileInputStream(f)){copy(in,z,Long.MAX_VALUE);}z.closeEntry();
        }
        @Override public void onDestroy(){if(dm!=null)dm.unregisterDisplayListener(this);if(exec!=null)exec.shutdownNow();running=false;super.onDestroy();}
    }
}
