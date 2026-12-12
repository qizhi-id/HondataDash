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
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import java.util.zip.*;

public class MainActivity extends Activity {
    static final Charset UTF8=Charset.forName("UTF-8");
    static final long MIB=1024L*1024L;
    static final String[] STAGES={"原厂导航","达芬奇动态仪表","CarPlay＋达芬奇","CarPlay＋原厂仪表","其他"};
    private TextView status,progressText; private ProgressBar progressBar; private CheckBox root,apks;
    private Button startButton,stopButton,markButton,downloadButton,usbButton,pickerButton,rebuildButton,recoverButton;
    static volatile String progressPhase=""; static volatile int progressPercent=-1;
    static volatile boolean packing=false, recovering=false;
    static void progress(String phase,int percent){progressPhase=phase;progressPercent=percent;}
    static int scaled(long done,long total,int from,int to){return total<=0?to:from+(int)Math.min(to-from,done*(to-from)/total);}
    static String amount(long n){return String.format(Locale.US,"%.1f MiB",n/(double)MIB);} private boolean usbPermissionPending; private static volatile boolean exporting;
    static volatile String exportStatus="尚未导出";
    static volatile String exportedPath="";
    private final Handler ui=new Handler();
    private final Runnable refresh=new Runnable(){public void run(){
        File latest=latestSession(getFilesDir());
        status.setText("本机 Android "+Build.VERSION.RELEASE+" / API "+Build.VERSION.SDK_INT+"\n"+Probe.state+"\n"+exportStatus+
            "\n"+(Probe.running?"采集进行中，可返回中控切换工况。":latest==null?"暂无报告。":report(latest).isFile()?"最近一次报告可导出。":"有未完成原始数据，可恢复导出。"));
        boolean busy=Probe.running||Probe.quiescing||exporting||packing||recovering;
        progressBar.setVisibility(progressPhase.isEmpty()?android.view.View.GONE:android.view.View.VISIBLE);
        progressText.setVisibility(progressPhase.isEmpty()?android.view.View.GONE:android.view.View.VISIBLE);
        if(!progressPhase.isEmpty()){progressBar.setIndeterminate(progressPercent<0);if(progressPercent>=0)progressBar.setProgress(progressPercent);progressText.setText(progressPhase+(progressPercent<0?"":"  "+progressPercent+"%"));}
        startButton.setEnabled(!busy);stopButton.setEnabled(Probe.running&&!Probe.stopping);markButton.setEnabled(Probe.running&&!Probe.stopping);
        boolean ready=!busy&&latest!=null;
        downloadButton.setEnabled(ready);usbButton.setEnabled(ready);pickerButton.setEnabled(ready);rebuildButton.setEnabled(ready);recoverButton.setEnabled(!busy);
        ui.postDelayed(this,250);
    }};
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        ScrollView scroll=new ScrollView(this); LinearLayout l=new LinearLayout(this);
        l.setOrientation(1);l.setPadding(16,10,16,10);scroll.addView(l);setContentView(scroll);
        TextView title=new TextView(this);title.setText("ClusterProbe R04");title.setTextSize(22);l.addView(title);
        progressText=new TextView(this);progressText.setTextSize(17);l.addView(progressText);
        progressBar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progressBar.setMax(100);l.addView(progressBar,new LinearLayout.LayoutParams(-1,-2));
        status=new TextView(this);l.addView(status);
        TextView help=new TextView(this);help.setText("停车操作。启动一次，初始化完成后按顺序切换：原厂导航 → 达芬奇动态仪表 → CarPlay＋达芬奇 → CarPlay＋原厂仪表。每段保持约60秒；通知栏可标记，最后结束并导出。");l.addView(help);
        root=new CheckBox(this);root.setText("使用已有 Root 增强只读诊断（可选）");l.addView(root);
        apks=new CheckBox(this);apks.setText("导出匹配的厂商/仪表/CarPlay 安装包（可选）");l.addView(apks);
        startButton=button(l,"开始完整采集",v->{
            if(Probe.running||Probe.quiescing||exporting||packing||recovering)return;
            new AlertDialog.Builder(this).setMessage("仅停车时操作。诊断不连接网络、不写系统、不控制显示或CAN。系统日志及应用元数据可能包含厂商信息，请审查ZIP后再分享。Root仅使用已有授权。")
                .setNegativeButton("取消",null).setPositiveButton("开始",(d,w)->startProbe(root.isChecked(),apks.isChecked())).show();
        });
        markButton=button(l,"标记当前工况",v->{
            if(!Probe.running)return;
            new AlertDialog.Builder(this).setItems(STAGES,(d,w)->startService(new Intent(this,Probe.class).setAction("mark").putExtra("marker",STAGES[w]))).show();
        });
        stopButton=button(l,"结束采集并整理报告",v->{if(Probe.running&&!Probe.stopping){progress("正在停止采集，等待最后一组快照",-1);startService(new Intent(this,Probe.class).setAction("stop"));}});
        downloadButton=button(l,"保存到 Download 文件夹",v->exportDownloads());
        usbButton=button(l,"直接保存到车机 U 盘",v->exportUsb());
        pickerButton=button(l,"其他保存位置（系统文件选择器）",v->chooseExport());
        rebuildButton=button(l,"重新整理最近报告（不重新采集）",v->rebuild());
        recoverButton=button(l,"恢复 R03 已采集数据（需已有 Root）",v->recoverR03());
        ui.post(refresh);
    }
    void startProbe(boolean r,boolean a){
        Intent i=new Intent(this,Probe.class).setAction("start").putExtra("root",r).putExtra("apks",a);
        try{if(Build.VERSION.SDK_INT>=26)Modern26.start(this,i);else startService(i);}
        catch(Exception e){Probe.state="无法启动服务："+e;}
    }
    private Button button(LinearLayout l,String name,android.view.View.OnClickListener cb){Button b=new Button(this);b.setText(name);b.setOnClickListener(cb);l.addView(b);return b;}
    @Override protected void onDestroy(){ui.removeCallbacks(refresh);super.onDestroy();}
    private boolean canExport(){if(Probe.running||Probe.quiescing||exporting||packing||recovering){exportStatus="采集或整理正在进行";toast(exportStatus);return false;}if(latestSession(getFilesDir())==null){exportStatus="暂无诊断数据";toast(exportStatus);return false;}return true;}
    private void chooseExport(){
        if(!canExport())return;if(Build.VERSION.SDK_INT<19){exportDownloads();return;}
        Intent i=new Intent("android.intent.action.CREATE_DOCUMENT").addCategory(Intent.CATEGORY_OPENABLE).setType("application/zip").putExtra(Intent.EXTRA_TITLE,"ClusterProbe-R04-"+System.currentTimeMillis()+".zip");
        try{startActivityForResult(i,10);}catch(Exception e){if(Build.VERSION.SDK_INT<29)exportDownloads();else toast("系统未提供文件保存器，原始数据已保留");}
    }
    @Override protected void onActivityResult(int req,int result,Intent data){
        super.onActivityResult(req,result,data);if(req!=10||result!=RESULT_OK||data==null||data.getData()==null||!canExport())return;
        final android.net.Uri uri=data.getData();
        performExport(src->{
            ParcelFileDescriptor pfd=getContentResolver().openFileDescriptor(uri,"w");
            if(pfd==null)throw new IOException("null descriptor");
            try(FileOutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(pfd);InputStream in=new FileInputStream(src)){
                copyProgress(in,out,src.length(),0,75,"写入所选位置");progress("正在同步写入缓存",76);out.flush();out.getFD().sync();
            }
            progress("正在重新读取所选位置并校验",85);
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null||!digestStream(in).equals(digest(src)))throw new IOException("目标文件校验不一致");
            }
            return "ZIP已保存并校验至选定位置";
        });
    }
    void exportDownloads(){
        if(!canExport())return;
        if(Build.VERSION.SDK_INT>=29){chooseExport();return;}
        if(Build.VERSION.SDK_INT>=23&&!Modern23.hasStorage(this)){exportStatus="等待存储权限";Modern23.requestStorage(this);return;}
        performExport(src->{
            File folder=Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            try{return saveVerified(src,folder);}
            catch(Exception first){
                android.util.Log.w("ClusterProbe","Download export failed; storage="+Environment.getExternalStorageState()+" path="+folder,first);
                File fallback=getExternalFilesDir(null);
                if(fallback==null)throw new IOException("Download unavailable ("+first+"); external app directory unavailable");
                try{return saveVerified(src,fallback);}
                catch(Exception second){throw new IOException("Download: "+first+"; fallback: "+second);}
            }
        });
    }
    private void exportUsb(){
        if(!canExport())return;
        if(Build.VERSION.SDK_INT>=23&&!Modern23.hasStorage(this)){usbPermissionPending=true;exportStatus="等待 U 盘存储权限";Modern23.requestStorage(this);return;}
        performExport(src->{
            StringBuilder failures=new StringBuilder();
            for(String path:new String[]{"/mnt/usbdrive1","/mnt/usbdrive2","/mnt/usbdrive3","/mnt/usb_storage","/mnt/udisk","/storage/udisk"}){
                File folder=new File(path);
                // Never create a mount point or write to a missing/unmounted volume.
                if(!folder.isDirectory()||!isMountedVolume(folder))continue;
                try{return saveVerified(src,folder);}catch(Exception e){failures.append(path).append(": ").append(e).append("; ");}
            }
            throw new IOException("未找到可写的已挂载 U 盘；请保留原始报告，使用 Download 或文件选择器。"+failures);
        });
    }
    static boolean isMountedVolume(File dir){
        try(BufferedReader r=new BufferedReader(new InputStreamReader(new FileInputStream("/proc/mounts"),UTF8))){
            String canonical=dir.getCanonicalPath();String line;
            while((line=r.readLine())!=null){
                String[] fields=line.split(" ");
                if(fields.length>=4&&(fields[1].equals(dir.getAbsolutePath())||fields[1].equals(canonical))&&Arrays.asList(fields[3].split(",")).contains("rw"))return true;
            }
        }catch(Exception ignored){}return false;
    }
    static long copyProgress(InputStream in,OutputStream out,long size,int from,int to,String phase)throws IOException{
        byte[] b=new byte[65536];long total=0,last=0;int n;
        progress(phase+"  "+amount(0)+" / "+amount(size),from);
        while((n=in.read(b))!=-1){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("interrupted");
            if(total+n>size)throw new IOException("source size changed");out.write(b,0,n);total+=n;
            long now=SystemClock.elapsedRealtime();if(now-last>=200){progress(phase+"  "+amount(total)+" / "+amount(size),scaled(total,size,from,to));last=now;}
        }
        if(total!=size)throw new IOException("copy incomplete "+total+"/"+size);
        progress(phase+"  "+amount(total)+" / "+amount(size),to);return total;
    }
    static String saveVerified(File src,File folder)throws Exception{
        if(!folder.isDirectory()&&!folder.mkdirs()&&!folder.isDirectory())throw new IOException("Cannot create "+folder);
        // Keep previous exports intact; do not publish a .zip until the temporary file is flushed and verified.
        File dst=new File(folder,src.getName());
        if(dst.exists())dst=new File(folder,src.getName().replace(".zip","-"+System.currentTimeMillis()+".zip"));
        File tmp=new File(folder,dst.getName()+".part");boolean published=false;
        try{
            if(folder.getUsableSpace()>0&&folder.getUsableSpace()<src.length())throw new IOException("Not enough space");
            String sourceDigest=digest(src);
            try(InputStream in=new FileInputStream(src);FileOutputStream out=new FileOutputStream(tmp)){
                copyProgress(in,out,src.length(),0,70,"写入 "+folder.getAbsolutePath());
                progress("同步存储缓存，请勿拔出 U 盘",72);out.flush();out.getFD().sync();
            }
            progress("校验临时文件 SHA256",76);
            if(tmp.length()!=src.length()||!digest(tmp).equals(sourceDigest))throw new IOException("Temporary file integrity mismatch");
            progress("发布 ZIP 文件",82);
            if(!tmp.renameTo(dst))throw new IOException("Rename failed; use another export location");
            published=true;
            try(RandomAccessFile sync=new RandomAccessFile(dst,"rw")){sync.getFD().sync();}
            progress("重新读取最终 ZIP 并校验",90);
            if(dst.length()!=src.length()||!digest(dst).equals(sourceDigest))throw new IOException("Export integrity mismatch");
            verifyZip(dst,true,91,98);
            progress("同步目录记录，请勿拔出 U 盘",99);
            if(Build.VERSION.SDK_INT>=21)Modern21.syncDirectory(folder);
            else syncLegacyStorage();
            return dst.getAbsolutePath();
        }catch(Exception e){if(published)dst.delete();throw e;}
        finally{if(tmp.exists())tmp.delete();}
    }
    static void syncLegacyStorage()throws Exception{
        java.lang.Process p=new ProcessBuilder("/system/bin/sh","-c","sync").redirectErrorStream(true).start();
        try{long end=SystemClock.elapsedRealtime()+30000;while(SystemClock.elapsedRealtime()<end){
            try{if(p.exitValue()!=0)throw new IOException("Legacy storage sync failed");return;}catch(IllegalThreadStateException e){Thread.sleep(100);}
        }throw new IOException("Legacy storage sync timed out");}finally{p.destroy();}
    }
    static String digestStream(InputStream in)throws Exception{
        MessageDigest md=MessageDigest.getInstance("SHA-256");byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)md.update(b,0,n);return hex(md.digest());
    }
    static String digest(File file)throws Exception{try(InputStream in=new FileInputStream(file)){return digestStream(in);}}
    @android.annotation.TargetApi(23) @Override public void onRequestPermissionsResult(int r,String[] p,int[] grants){
        super.onRequestPermissionsResult(r,p,grants);if(r==20){if(grants.length>0&&grants[0]==PackageManager.PERMISSION_GRANTED){boolean usb=usbPermissionPending;usbPermissionPending=false;if(usb)exportUsb();else exportDownloads();}else{usbPermissionPending=false;exportStatus="未获得存储权限，可选择其他保存位置";toast(exportStatus);}}
    }
    interface Exporter {String save(File src)throws Exception;}
    private void performExport(Exporter e){
        if(!canExport())return;exporting=true;exportStatus="正在导出";exportedPath="";progress("检查源报告",-1);
        final File dir=latestSession(getFilesDir());
        new Thread(()->{try{
            File src=report(dir);if(!src.isFile())src=pack(dir,true);
            else try{verifyZip(src,false);}catch(Exception bad){progress("原报告结构异常，重新整理",-1);src=pack(dir,true);}
            String dest=e.save(src);exportedPath=dest;exportStatus="导出成功："+dest;progress("保存并校验完成，请安全弹出 U 盘",100);exporting=false;runOnUiThread(()->{if(!isFinishing())new AlertDialog.Builder(this).setTitle("保存成功，校验通过").setMessage(dest+"\n\n文件已同步并重新校验。如使用 U 盘，请通过车机安全弹出后再拔出。").setPositiveButton("确定",null).show();});
        }catch(Exception ex){exportStatus="导出失败，原始数据保留："+ex;progress("保存失败，可重新保存或整理",-1);exporting=false;android.util.Log.e("ClusterProbe",exportStatus,ex);runOnUiThread(()->toast(exportStatus));}}).start();
    }
    private void toast(String s){Toast.makeText(this,s,Toast.LENGTH_LONG).show();}
    static File latestSession(File parent){
        File pointer=new File(parent,"latest-session.txt");
        if(pointer.isFile())try(BufferedReader reader=new BufferedReader(new InputStreamReader(new FileInputStream(pointer),UTF8))){
            String name=reader.readLine();if(name!=null&&name.matches("session-[0-9]+")){File d=new File(parent,name);if(d.isDirectory())return d;}
        }catch(IOException ignored){}
        File[] files=parent.listFiles();File best=null;if(files!=null)for(File f:files)if(f.isDirectory()&&f.getName().startsWith("session-")&&(best==null||f.lastModified()>best.lastModified()))best=f;return best;
    }
    static File report(File dir){return new File(dir.getParentFile(),"ClusterProbe-R04-"+dir.getName()+".zip");}
    static long copy(InputStream in,OutputStream out,long max)throws IOException{
        byte[] b=new byte[32768];long total=0;int n;
        while((n=in.read(b))!=-1){if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("interrupted");if(total+n>max)throw new IOException("size limit");out.write(b,0,n);total+=n;}return total;
    }
    static void writeFile(File f,String s)throws IOException{
        File parent=f.getParentFile();if(!parent.isDirectory()&&!parent.mkdirs()&&!parent.isDirectory())throw new IOException("mkdir "+parent);
        try(FileOutputStream out=new FileOutputStream(f)){out.write(s.getBytes(UTF8));}
    }
    static String hex(byte[] bytes){StringBuilder b=new StringBuilder();for(byte x:bytes)b.append(String.format(Locale.US,"%02x",x&255));return b.toString();}
    static void collectFiles(File f,List<File> files)throws IOException{
        if(f.isDirectory()){File[] a=f.listFiles();if(a==null)throw new IOException("list failed "+f);Arrays.sort(a);for(File child:a)collectFiles(child,files);}
        else if(f.isFile())files.add(f);
    }
    static synchronized File pack(File dir,boolean recovery)throws Exception{
        if(dir==null||!dir.isDirectory())throw new IOException("missing session");
        packing=true;File dst=report(dir),tmp=new File(dst.getPath()+".part");
        try{
            progress("统计待整理文件",-1);
            if(recovery&&!new File(dir,"capture-complete.txt").isFile())writeFile(new File(dir,"RECOVERED_PARTIAL.txt"),"Recovered after interrupted session; missing stages or files must not be treated as absent services.\n");
            List<File> files=new ArrayList<>();collectFiles(dir,files);
            long total=0,done=0;for(File f:files)total+=f.length();
            StringBuilder manifest=new StringBuilder("SHA256  BYTES  PATH\n");
            try(FileOutputStream fos=new FileOutputStream(tmp);ZipOutputStream z=new ZipOutputStream(new BufferedOutputStream(fos,65536))){
                int index=0;byte[] buffer=new byte[65536];long last=0;
                for(File f:files){
                    String path=dir.toURI().relativize(f.toURI()).getPath();long size=0;
                    MessageDigest md=MessageDigest.getInstance("SHA-256");z.putNextEntry(new ZipEntry(path));index++;
                    try(InputStream in=new FileInputStream(f)){
                        int n;while((n=in.read(buffer))!=-1){
                            z.write(buffer,0,n);md.update(buffer,0,n);size+=n;done+=n;
                            long now=SystemClock.elapsedRealtime();if(now-last>=200){progress("压缩 "+index+"/"+files.size()+"  "+amount(done)+" / "+amount(total),scaled(done,total,0,75));last=now;}
                        }
                    }
                    z.closeEntry();manifest.append(hex(md.digest())).append("  ").append(size).append("  ").append(path).append("\n");
                }
                z.putNextEntry(new ZipEntry("SHA256-MANIFEST.txt"));z.write(manifest.toString().getBytes(UTF8));z.closeEntry();
                progress("写入 ZIP 中央目录并同步缓存",76);z.finish();z.flush();fos.getFD().sync();
            }
            verifyZip(tmp,true);
            if(dst.exists()){
                // Preserve the previous file until the replacement has been fully validated.
                File old=new File(dst.getPath()+".previous");if(old.exists()&&!old.delete())throw new IOException("old backup exists");
                if(!dst.renameTo(old))throw new IOException("backup rename failed");
                if(!tmp.renameTo(dst)){old.renameTo(dst);throw new IOException("ZIP rename failed");}
                old.delete();
            }else if(!tmp.renameTo(dst))throw new IOException("ZIP rename failed");
            progress("整理并校验完成",100);return dst;
        }finally{packing=false;if(tmp.exists())tmp.delete();}
    }
    static void verifyZip(File f,boolean showProgress)throws Exception{verifyZip(f,showProgress,78,99);}
    static void verifyZip(File f,boolean showProgress,int from,int to)throws Exception{
        // Verify classic single-volume ZIP EOCD and central directory, then every entry against the manifest.
        try(RandomAccessFile r=new RandomAccessFile(f,"r")){
            long len=r.length();if(len<22)throw new IOException("ZIP too short");
            int n=(int)Math.min(len,65557);byte[] tail=new byte[n];r.seek(len-n);r.readFully(tail);
            int end=-1;for(int i=n-22;i>=0;i--){
                if((tail[i]&255)==0x50&&(tail[i+1]&255)==0x4b&&(tail[i+2]&255)==5&&(tail[i+3]&255)==6&&i+22+u16(tail,i+20)==n){end=i;break;}
            }
            if(end<0)throw new IOException("ZIP end record missing or truncated");
            long centralSize=u32(tail,end+12),centralOffset=u32(tail,end+16);
            if(u16(tail,end+4)!=0||u16(tail,end+6)!=0||u16(tail,end+8)!=u16(tail,end+10)||centralOffset+centralSize!=len-n+end)throw new IOException("invalid ZIP central directory");
        }
        try(ZipFile z=new ZipFile(f)){
            ZipEntry entry=z.getEntry("SHA256-MANIFEST.txt");if(entry==null||entry.getSize()>4*MIB)throw new IOException("missing or oversized manifest");
            String manifest;
            try(InputStream in=z.getInputStream(entry);ByteArrayOutputStream out=new ByteArrayOutputStream()){copy(in,out,4*MIB);manifest=new String(out.toByteArray(),UTF8);}
            Set<String> seen=new HashSet<>();long total=0,done=0;List<String[]> rows=new ArrayList<>();
            for(String line:manifest.split("\n")){
                if(line.startsWith("SHA256")||line.isEmpty())continue;
                String[] p=line.split("  ",3);if(p.length!=3||!p[0].matches("[0-9a-f]{64}")||!seen.add(p[2])||p[2].equals("SHA256-MANIFEST.txt"))throw new IOException("invalid manifest row");
                ZipEntry e=z.getEntry(p[2]);if(e==null||e.isDirectory()||e.getSize()!=Long.parseLong(p[1]))throw new IOException("entry size or path mismatch "+p[2]);
                total+=e.getSize();rows.add(p);
            }
            if(rows.isEmpty()||rows.size()!=z.size()-1)throw new IOException("manifest coverage mismatch");
            byte[] buf=new byte[65536];int index=0;long last=0;
            for(String[] p:rows){
                ZipEntry e=z.getEntry(p[2]);MessageDigest md=MessageDigest.getInstance("SHA-256");CRC32 crc=new CRC32();long size=0;index++;
                try(InputStream in=z.getInputStream(e)){
                    int n;while((n=in.read(buf))!=-1){
                        size+=n;done+=n;md.update(buf,0,n);crc.update(buf,0,n);
                        long now=SystemClock.elapsedRealtime();if(showProgress&&now-last>=200){progress("校验 "+index+"/"+rows.size()+"  "+amount(done)+" / "+amount(total),scaled(done,total,from,to));last=now;}
                    }
                }
                if(size!=e.getSize()||crc.getValue()!=e.getCrc()||!hex(md.digest()).equals(p[0]))throw new IOException("entry integrity mismatch "+p[2]);
            }
        }
    }
    static int u16(byte[] a,int i){return (a[i]&255)|((a[i+1]&255)<<8);}
    static long u32(byte[] a,int i){return (long)u16(a,i)|((long)u16(a,i+2)<<16);}
    private void rebuild(){
        if(!canExport())return;final File dir=latestSession(getFilesDir());packing=true;
        new Thread(()->{try{File dst=pack(dir,true);exportStatus="报告已重新整理："+dst.getName();progress("整理完成，可以保存",100);}
            catch(Exception e){exportStatus="重新整理失败："+e;progress("原始数据保留",-1);}finally{packing=false;}}).start();
    }
    private void recoverR03(){
        if(Probe.running||Probe.quiescing||exporting||packing||recovering)return;
        new AlertDialog.Builder(this).setTitle("恢复旧版采集数据").setMessage("仅在车机已有 Root 时读取旧版 ClusterProbe R03 自己的诊断目录。不卸载旧版，不写入旧版目录，不重新采集。")
            .setNegativeButton("取消",null).setPositiveButton("恢复",(d,w)->{
                recovering=true;progress("读取 R03 已采集数据",-1);
                new Thread(()->{try{
                    File dir=LegacyRecovery.recover(getFilesDir());
                    File dst=pack(dir,true);
                    writeFile(new File(getFilesDir(),"latest-session.txt"),dir.getName()+"\n");
                    exportStatus="R03 数据已恢复："+dst.getName();progress("恢复并整理完成，可以保存",100);
                }catch(Exception e){exportStatus="恢复失败："+e;progress("旧版数据未修改，请保留 R03",-1);}
                finally{recovering=false;}}).start();
            }).show();
    }
    @android.annotation.TargetApi(20) static class Modern20 {static void append(Display d,StringBuilder b){b.append(" state=").append(d.getState());}}
    @android.annotation.TargetApi(21) static class Modern21 {static String abis(){return Arrays.toString(Build.SUPPORTED_ABIS);}static String[] splits(ApplicationInfo a){return a.splitSourceDirs;}
        static void syncDirectory(File folder)throws Exception{
            java.io.FileDescriptor fd=null;
            try{fd=android.system.Os.open(folder.getAbsolutePath(),android.system.OsConstants.O_RDONLY|android.system.OsConstants.O_DIRECTORY,0);android.system.Os.fsync(fd);}
            catch(android.system.ErrnoException e){
                // FAT/FUSE may not implement directory fsync; use legacy sync command instead.
                if(e.errno!=android.system.OsConstants.EINVAL&&e.errno!=android.system.OsConstants.EPERM&&e.errno!=android.system.OsConstants.EACCES&&e.errno!=android.system.OsConstants.ENOSYS)throw e;
                syncLegacyStorage();
            }finally{if(fd!=null)android.system.Os.close(fd);}
        }
    }
    @android.annotation.TargetApi(23) static class Modern23 {
        static void append(Display d,StringBuilder b){b.append(" mode=").append(d.getMode());for(Display.Mode m:d.getSupportedModes())b.append(" supported=").append(m);}
        static boolean hasStorage(Activity a){return a.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED;}
        static void requestStorage(Activity a){a.requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},20);}
    }
    @android.annotation.TargetApi(26) static class Modern26 {
        static void start(Context c,Intent i){c.startForegroundService(i);}
        static Notification.Builder notification(Service s){NotificationManager nm=(NotificationManager)s.getSystemService(NOTIFICATION_SERVICE);nm.createNotificationChannel(new NotificationChannel("probe","ClusterProbe",NotificationManager.IMPORTANCE_LOW));return new Notification.Builder(s,"probe");}
    }

    public static class Probe extends Service implements DisplayManager.DisplayListener {
        static volatile boolean running=false;static volatile String state="尚未开始";
        static volatile boolean staticDone=false,quiescing=false,stopping=false;
        private ScheduledExecutorService dynamic;private ExecutorService statics;private File dir;private DisplayManager dm;
        private volatile boolean useRoot,finishing;private boolean copyApks;
        private long begin,lastDisplayEvent;private volatile long readyTime;private int seq,period,stage;
        private final Object logLock=new Object();
        private final Set<String> marked=Collections.synchronizedSet(new LinkedHashSet<String>());
        private static final Pattern CANDIDATE=Pattern.compile("honda|caska|davinci|da.vinci|达芬奇|carplay|car.play|cluster|instrument|navigation|autohack|hondahack|仪表|卡仕达|andromeda|lvds|carservice|car.service|canbus|can.bus|autokit|zlink|tlink|automotive|mirrorlink|androidauto|carlink|easyconnect|car.link|da.fen.qi|dfq|mitsubishi|clarion|microntek|com[.]syu|com[.]ts[.]|hmi|vehicle|车机|互联|导航|投屏|车况",Pattern.CASE_INSENSITIVE);
        private static final Pattern DISPLAY=Pattern.compile("display|cluster|instrument|hdmi|lvds|carplay|davinci|honda|caska|presentation|navigation|surfaceflinger|graphics|lcd|hwc|mcurrentfocus|mfocusedapp|mresumedactivity|mowneruid|mownerpackage|window #[0-9]+|permission denial|permission denied|not found|unknown option|not supported|^exit=|^ERROR|^truncated=",Pattern.CASE_INSENSITIVE);
        private static final Pattern SENSITIVE=Pattern.compile("serialno|serial number|hardware id|password|passwd|token|macaddr|account=|email=|latitude|longitude|destination|phone number",Pattern.CASE_INSENSITIVE);
        @Override public IBinder onBind(Intent i){return null;}
        @Override public int onStartCommand(Intent i,int flags,int id){
            String a=i==null?"":i.getAction();
            if("start".equals(a)&&!running&&!quiescing){
                running=true;staticDone=false;finishing=false;stopping=false;progress("",-1);seq=0;period=0;stage=0;marked.clear();useRoot=false;readyTime=0;begin=SystemClock.elapsedRealtime();
                state="初始化中，请先保留当前页面";copyApks=i.getBooleanExtra("apks",false);boolean wantRoot=i.getBooleanExtra("root",false);
                try{
                    notification();
                    dir=new File(getFilesDir(),"session-"+System.currentTimeMillis());if(!dir.mkdirs())throw new IOException("mkdir failed");
                    writeFile(new File(getFilesDir(),"latest-session.txt"),dir.getName()+"\n");
                    write("README.txt","R04 diagnostic only. No network, CAN, display ownership, or system changes. All times wall ms and elapsed ms. Denied/unsupported/empty/truncated are not evidence of absence.\n");
                    event("start SDK="+Build.VERSION.SDK_INT);
                    if(dir.getUsableSpace()<16*MIB)event("WARNING low storage: "+dir.getUsableSpace());
                    dynamic=Executors.newSingleThreadScheduledExecutor();statics=Executors.newSingleThreadExecutor();
                    dm=(DisplayManager)getSystemService(DISPLAY_SERVICE);if(dm==null)event("DisplayManager unavailable");else dm.registerDisplayListener(this,new Handler(Looper.getMainLooper()));
                    dynamic.execute(()->snapshot("initial",true));
                    statics.execute(()->init(wantRoot));
                    dynamic.scheduleWithFixedDelay(()->{if(!finishing){snapshot("periodic",++period%3==0);long now=SystemClock.elapsedRealtime();if((readyTime>0&&now-readyTime>=900000)||now-begin>=1800000)finish();}},10,10,TimeUnit.SECONDS);
                }catch(Exception e){event("start failed "+e);state="启动失败，已保留数据："+e;running=false;stopForeground(true);stopSelf();}
            }else if("mark".equals(a)&&running&&!finishing&&dynamic!=null){
                String label=i.getStringExtra("marker");if(label==null)label=STAGES[Math.min(stage++,STAGES.length-1)];final String s=label;
                marked.add(s);long when=SystemClock.elapsedRealtime();event("marker-request "+s+" elapsed="+when);
                dynamic.execute(()->snapshot("marker "+s+" requested="+when,true));
            }else if("stop".equals(a)&&running&&!finishing&&dynamic!=null){finish();}
            else if(!running){stopSelf(id);}
            return START_NOT_STICKY;
        }
        private void notification(){
            Notification.Builder n=Build.VERSION.SDK_INT>=26?Modern26.notification(this):new Notification.Builder(this);
            int flags=PendingIntent.FLAG_UPDATE_CURRENT;if(Build.VERSION.SDK_INT>=23)flags|=PendingIntent.FLAG_IMMUTABLE;
            PendingIntent open=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class),flags);
            PendingIntent mark=PendingIntent.getService(this,2,new Intent(this,Probe.class).setAction("mark"),flags);
            PendingIntent stop=PendingIntent.getService(this,3,new Intent(this,Probe.class).setAction("stop"),flags);
            n.setSmallIcon(android.R.drawable.ic_menu_info_details).setContentTitle("ClusterProbe 后台采集").setContentText("停车操作；依次切换并标记四种工况").setOngoing(true).setContentIntent(open).addAction(android.R.drawable.ic_menu_edit,"下一工况",mark).addAction(android.R.drawable.ic_menu_close_clear_cancel,"结束",stop);
            startForeground(108,n.build());
        }
        private void init(boolean wantRoot){
            try{
                String[] props={"ro.product.manufacturer","ro.product.brand","ro.product.model","ro.product.device","ro.product.board","ro.board.platform","ro.hardware","ro.build.version.release","ro.build.version.sdk","ro.build.version.incremental","ro.build.display.id","ro.build.fingerprint","ro.build.type","ro.build.tags","ro.product.cpu.abi","ro.product.cpu.abilist","ro.boot.hardware"};
                StringBuilder hw=new StringBuilder("SDK="+Build.VERSION.SDK_INT+"\nrelease="+Build.VERSION.RELEASE+"\nmanufacturer="+Build.MANUFACTURER+"\nmodel="+Build.MODEL+"\nABIs="+(Build.VERSION.SDK_INT>=21?Modern21.abis():Build.CPU_ABI+","+Build.CPU_ABI2)+"\n");
                ActivityManager.MemoryInfo mi=new ActivityManager.MemoryInfo();ActivityManager am=(ActivityManager)getSystemService(ACTIVITY_SERVICE);if(am!=null){am.getMemoryInfo(mi);hw.append("RAM=").append(mi.totalMem).append("\n");}
                hw.append("usableStorage=").append(dir.getUsableSpace()).append("\n");
                String allProps=command("getprop",false,5000);for(String p:props)for(String line:allProps.split("\n"))if(line.startsWith("["+p+"]"))hw.append(line).append("\n");
                write("hardware.txt",hw.toString());
                String id=wantRoot?command("id",true,10000):"not requested";
                useRoot=wantRoot&&id.contains("uid=0")&&id.startsWith("exit=0\n");write("root-status.txt",id);event("root requested="+wantRoot+" granted="+useRoot);
                capture("services","service list",false);
                capture("packages_system","pm list packages -s -f",false);
                capture("display_sysfs","ls -l /sys/class/drm /sys/class/graphics /dev/graphics /sys/class/switch",false);
                capture("cpu","cat /proc/cpuinfo",true);capture("memory","cat /proc/meminfo",false);
                capture("vendor_framework","ls -l /system/framework /vendor/framework /system/lib/hw /vendor/lib/hw",false);
                write("display_properties.txt",filter(allProps,DISPLAY,1000));
                capture("surface_displays","dumpsys SurfaceFlinger --display-id",false);
                write("surface_flinger_filtered.txt",filter(read("dumpsys SurfaceFlinger",5000),DISPLAY,800));
                capture("hardware_display_service","dumpsys hdmi_control",false);
                write("window_displays.txt",filter(read("dumpsys window displays",5000),DISPLAY,1000));
                write("active_services_filtered.txt",filter(read("dumpsys activity services",5000),DISPLAY,1200));
                inventory();
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("static capture interrupted");
                write("static-complete.txt","Static pass finished. See inventory and command exit/coverage records.\n");
            }catch(Exception e){event("static failed "+e);write("static-error.txt",e.toString());}
            finally{staticDone=true;readyTime=SystemClock.elapsedRealtime();event("static finished");if(!finishing)state="静态采集结束；现在依次切换四种工况";}
        }
        private void inventory(){
            PackageManager pm=getPackageManager();StringBuilder all=new StringBuilder();ArrayList<PackageInfo> candidates=new ArrayList<>();Map<String,Integer> scores=new HashMap<>();
            long usable=dir.getUsableSpace();long left=Math.min(120*MIB,Math.max(0,(usable-48*MIB)/2));
            event("APK budget bytes="+left+" free="+usable);
            List<PackageInfo> packages=pm.getInstalledPackages(0);
            for(PackageInfo p:packages){
                if(Thread.currentThread().isInterrupted())break;
                try{
                    ApplicationInfo ai=p.applicationInfo;if(ai==null)continue;String name=p.packageName,label=String.valueOf(pm.getApplicationLabel(ai));boolean sys=(ai.flags&ApplicationInfo.FLAG_SYSTEM)!=0;
                    all.append(name).append(" | ").append(label).append(" | ").append(p.versionName).append(" | system=").append(sys).append(" | ").append(ai.sourceDir).append("\n");
                    if(name.equals(getPackageName()))continue;
                    PackageInfo detail=pm.getPackageInfo(name,PackageManager.GET_ACTIVITIES|PackageManager.GET_SERVICES|PackageManager.GET_RECEIVERS|PackageManager.GET_PROVIDERS|PackageManager.GET_PERMISSIONS);
                    StringBuilder s=new StringBuilder(name+"\nlabel="+label+"\nversion="+p.versionName+"\nsource="+ai.sourceDir+"\nflags="+ai.flags+"\nrequestedPermissions="+Arrays.toString(detail.requestedPermissions)+"\n");
                    if(detail.activities!=null)for(ActivityInfo x:detail.activities)s.append("activity ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(detail.services!=null)for(ServiceInfo x:detail.services)s.append("service ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(detail.receivers!=null)for(ActivityInfo x:detail.receivers)s.append("receiver ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(detail.providers!=null)for(ProviderInfo x:detail.providers)s.append("provider ").append(x.name).append(" authority=").append(x.authority).append(" exported=").append(x.exported).append("\n");
                    write("packages/"+name+".txt",s.toString());
                    boolean match=CANDIDATE.matcher(name+" "+label+" "+s).find();if(match||(sys&&isVendorPackage(name))){candidates.add(p);scores.put(name,match?Math.max(2,priority(p)):0);}
                }catch(Exception e){event("package metadata failed "+p.packageName+" "+e);}
            }
            write("packages_inventory.txt",all.toString());event("packages="+packages.size()+" candidates="+candidates.size());
            if(!copyApks){event("APK export not requested");return;}
            Collections.sort(candidates,(a,b)->scores.get(b.packageName)-scores.get(a.packageName));
            for(PackageInfo p:candidates){
                if(Thread.currentThread().isInterrupted())break;ApplicationInfo ai=p.applicationInfo;
                ArrayList<String> paths=new ArrayList<>();paths.add(ai.sourceDir);if(Build.VERSION.SDK_INT>=21){String[] splits=Modern21.splits(ai);if(splits!=null)paths.addAll(Arrays.asList(splits));}
                for(int idx=0;idx<paths.size();idx++){
                    if(Thread.currentThread().isInterrupted())break;File src=new File(paths.get(idx));File dst=new File(dir,"apks/"+p.packageName+"/"+idx+".apk");
                    boolean normal=src.isFile()&&src.canRead();
                    long limit=Math.min(left,Math.max(0,(dir.getUsableSpace()-48*MIB)/2));
                    if(limit<=0||src.length()>limit){event("APK budget/storage skip "+p.packageName+" "+idx+" bytes="+src.length());continue;}
                    if(!normal&&!useRoot){event("APK unreadable "+p.packageName+" "+idx);continue;}
                    try{
                        dst.getParentFile().mkdirs();long size;
                        if(normal){try(InputStream in=new FileInputStream(src);OutputStream out=new FileOutputStream(dst)){size=copy(in,out,limit);}}
                        else size=rootCopyApk(src,dst,limit);
                        try(ZipFile z=new ZipFile(dst)){if(z.getEntry("AndroidManifest.xml")==null)throw new IOException("not an APK");}
                        left-=size;event("APK exported "+p.packageName+" index="+idx+" bytes="+size+" root="+(!normal));
                    }catch(Exception e){dst.delete();event("APK copy failed "+p.packageName+" "+e);}
                }
            }
        }
        private long rootCopyApk(File src,File dst,long limit)throws Exception{
            // Only PackageManager-reported APK paths, no arbitrary files or privileged writes.
            String path=src.getAbsolutePath();
            if(!path.matches("^/(system|vendor|data/app|product|oem|mnt/asec|system_ext|custom)/[A-Za-z0-9_./@+=,-]+[.]apk$")||path.contains("/../")||!useRoot)throw new IOException("unsupported APK source path");
            java.lang.Process p=new ProcessBuilder("su","-c","cat '"+path+"' 2>/dev/null").start();
            FutureTask<Long> task=new FutureTask<>(()->{try(InputStream in=p.getInputStream();OutputStream out=new FileOutputStream(dst)){return copy(in,out,limit);}});
            Thread worker=new Thread(task);worker.setDaemon(true);worker.start();
            try{
                long size=task.get(60,TimeUnit.SECONDS);
                long deadline=SystemClock.elapsedRealtime()+2000;Integer code=null;
                while(SystemClock.elapsedRealtime()<deadline){try{code=p.exitValue();break;}catch(IllegalThreadStateException e){Thread.sleep(50);}}
                if(code==null||code!=0||size<=0)throw new IOException("root APK read failed");
                return size;
            }finally{task.cancel(true);p.destroy();}
        }
        private boolean isVendorPackage(String name){
            return !name.equals("android")&&!name.startsWith("com.android.")&&!name.startsWith("com.google.")&&!name.startsWith("com.qualcomm.")&&!name.startsWith("com.mediatek.");
        }
        private int priority(PackageInfo p){
            String n=p.packageName.toLowerCase(Locale.US);if(n.contains("davinci")||n.contains("dfq")||n.contains("honda")||n.contains("caska")||n.contains("cluster"))return 3;
            if(n.contains("carplay")||n.contains("autokit")||n.contains("zlink")||n.contains("tlink"))return 2;return 1;
        }
        private void snapshot(String tag,boolean deep){
            if(dir==null)return;int n=++seq;String prefix=String.format(Locale.US,"snapshots/%04d-",n);
            try{
                StringBuilder b=new StringBuilder("wall="+System.currentTimeMillis()+" elapsed="+SystemClock.elapsedRealtime()+" marker="+tag+"\n");
                if(dm!=null){Set<Integer> presentations=new HashSet<>();for(Display d:dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION))presentations.add(d.getDisplayId());
                    for(Display d:dm.getDisplays()){
                        Point size=new Point(),real=new Point();d.getSize(size);d.getRealSize(real);DisplayMetrics m=new DisplayMetrics();d.getRealMetrics(m);
                        b.append("id=").append(d.getDisplayId()).append(" name=").append(d.getName()).append(" valid=").append(d.isValid()).append(" flags=").append(d.getFlags()).append(" presentation=").append(presentations.contains(d.getDisplayId())).append(" size=").append(size).append(" real=").append(real).append(" density=").append(m.densityDpi).append(" hz=").append(d.getRefreshRate()).append(" rotation=").append(d.getRotation());
                        if(Build.VERSION.SDK_INT>=20)Modern20.append(d,b);if(Build.VERSION.SDK_INT>=23)Modern23.append(d,b);b.append("\n");
                    }
                }else b.append("DisplayManager unavailable\n");
                write(prefix+"display.txt",b.toString());event("snapshot "+n+" "+tag);
            }catch(Exception e){event("display snapshot error "+e);write(prefix+"display-error.txt",e.toString());}
            if(deep){
                write(prefix+"dumpsys-display.txt",filter(read("dumpsys display",4500),null,3000));
                write(prefix+"window-filtered.txt",filter(read("dumpsys window windows",4500),DISPLAY,700));
                write(prefix+"activity-filtered.txt",filter(read("dumpsys activity activities",4500),DISPLAY,700));
                write(prefix+"system-display-log.txt",filter(read("logcat -d -t 1600 -v brief DisplayManagerService:V LocalDisplayAdapter:V OverlayDisplayAdapter:V VirtualDisplayAdapter:V SurfaceFlinger:V HDMIControlService:V HdmiControlService:V '*:S'",4500),null,1200));
            }
            if(!finishing&&staticDone)state="采集中：已完成 "+n+" 组快照";
        }
        private String filter(String raw,Pattern allow,int max){
            StringBuilder out=new StringBuilder();int n=0;
            for(String line:raw.split("\n")){
                if(SENSITIVE.matcher(line).find())continue;
                if(allow==null||allow.matcher(line).find()||line.startsWith("exit=")||line.startsWith("ERROR")||line.startsWith("truncated=")){if(n++>=max){out.append("[line limit reached]\n");break;}out.append(line).append("\n");}
            }
            if(out.length()==0)out.append("[no matching output]\n");return out.toString();
        }
        private String read(String cmd,long timeout){
            boolean r=useRoot;String out=command(cmd,r,timeout);
            if(r&&(!out.startsWith("exit=0\n")||out.contains("Permission denied")||out.contains("Permission Denial")||out.contains("not allowed"))){
                event("privileged read failed "+cmd);out+="\n[unprivileged fallback]\n"+command(cmd,false,timeout);
            }
            return out;
        }
        private void capture(String name,String cmd,boolean sanitize){String out=read(cmd,5000);write(name+".txt",sanitize?filter(out,null,2000):out);}
        private String command(String cmd,boolean privileged,long timeout){
            if(Thread.currentThread().isInterrupted())return "ERROR interrupted\n";
            final ByteArrayOutputStream bytes=new ByteArrayOutputStream();final boolean[] truncated={false};java.lang.Process p=null;
            try{
                p=new ProcessBuilder(privileged?new String[]{"su","-c",cmd}:new String[]{"/system/bin/sh","-c",cmd}).redirectErrorStream(true).start();
                final java.lang.Process child=p;Thread reader=new Thread(()->{try(InputStream in=child.getInputStream()){byte[] a=new byte[4096];int k;while((k=in.read(a))!=-1){int keep=Math.min(k,512*1024-bytes.size());if(keep>0)bytes.write(a,0,keep);if(keep<k)truncated[0]=true;}}catch(IOException ignored){}});
                reader.setDaemon(true);reader.start();long end=SystemClock.elapsedRealtime()+timeout;Integer code=null;
                while(SystemClock.elapsedRealtime()<end){try{code=p.exitValue();break;}catch(IllegalThreadStateException x){Thread.sleep(50);}}
                if(code==null)p.destroy();reader.join(500);if(reader.isAlive())p.destroy();
                String body=new String(bytes.toByteArray(),UTF8);
                return "exit="+(code==null?"TIMEOUT":code)+"\ntruncated="+(truncated[0]||reader.isAlive())+"\n"+(body.trim().isEmpty()?"[no output]":body)+"\n";
            }catch(InterruptedException e){Thread.currentThread().interrupt();return "ERROR interrupted\n";}catch(Exception e){return "ERROR "+e+"\n";}finally{if(p!=null)p.destroy();}
        }
        private void write(String path,String text){
            if(dir==null)return;try{writeFile(new File(dir,path),text);}catch(IOException e){event("write failed "+path+" "+e);}
        }
        private void event(String s){
            if(dir==null)return;synchronized(logLock){try(FileOutputStream out=new FileOutputStream(new File(dir,"timeline.txt"),true)){out.write((System.currentTimeMillis()+" "+SystemClock.elapsedRealtime()+" "+s+"\n").getBytes(UTF8));}catch(IOException ignored){}}
        }
        private void change(String kind,int id){
            long now=SystemClock.elapsedRealtime();if(!running||finishing||dynamic==null)return;event(kind+" "+id+" elapsed="+now);
            if(now-lastDisplayEvent<1500)return;lastDisplayEvent=now;
            try{dynamic.execute(()->snapshot(kind+"-"+id,false));}catch(RejectedExecutionException ignored){}
        }
        @Override public void onDisplayAdded(int id){change("display-added",id);}
        @Override public void onDisplayRemoved(int id){change("display-removed",id);}
        @Override public void onDisplayChanged(int id){change("display-changed",id);}
        private synchronized void finish(){
            if(finishing)return;finishing=true;stopping=true;state="结束采集，正在整理报告";progress("等待最后一组快照",-1);
            dynamic.execute(()->{
                try{
                    snapshot("final",true);
                    statics.shutdown();
                    long deadline=SystemClock.elapsedRealtime()+120000;
                    while(!statics.awaitTermination(1,TimeUnit.SECONDS)&&SystemClock.elapsedRealtime()<deadline){state="正在等待静态采集完成，再整理ZIP";progress("等待静态采集结束",-1);}
                    if(!statics.isTerminated()){event("static cancellation due to finalization timeout");statics.shutdownNow();if(!statics.awaitTermination(10,TimeUnit.SECONDS))throw new IOException("static worker could not stop; raw session retained");}
                    event("complete snapshots="+seq+" marked="+marked+" staticDone="+staticDone);
                    write("coverage.txt","snapshots="+seq+"\nmarked="+marked+"\nstatic-finished="+staticDone+"\nstatic-success="+new File(dir,"static-complete.txt").isFile()+"\nRoot="+useRoot+"\nAPK export requested="+copyApks+"\nEach command contains exit status and truncation. Missing markers or denied commands are not proof of absence.\n");
                    write("capture-complete.txt","Collection ended normally; individual files may contain permission or compatibility failures.\n");
                    File dst=pack(dir,false);state="报告完成："+dst.getName()+" ("+(dst.length()/1024)+" KiB)";progress("整理完成，可以保存",100);
                }catch(Exception e){event("finish failed "+e);state="整理失败，可恢复原始数据："+e;progress("整理失败，原始数据保留",-1);}
                finally{stopForeground(true);stopSelf();dynamic.shutdown();}
            });
        }
        @Override public void onDestroy(){
            if(dm!=null)try{dm.unregisterDisplayListener(this);}catch(Exception ignored){}
            if(!finishing&&running)event("service destroyed before normal completion");
            final ExecutorService d=dynamic,s=statics;quiescing=true;
            if(d!=null)d.shutdownNow();if(s!=null)s.shutdownNow();running=false;
            new Thread(()->{try{
                if(d!=null)while(!d.awaitTermination(1,TimeUnit.SECONDS)){}
                if(s!=null)while(!s.awaitTermination(1,TimeUnit.SECONDS)){}
            }catch(InterruptedException e){Thread.currentThread().interrupt();}finally{quiescing=false;stopping=false;}}).start();
            super.onDestroy();
        }
    }
}
