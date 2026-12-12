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
import static io.github.qizhi.clusterprobe.Session.Step;

public class MainActivity extends Activity {
    static final Charset UTF8=Charset.forName("UTF-8");
    static final long MIB=1024L*1024L;
    static final String[] STAGES={"原厂导航","达芬奇动态仪表","CarPlay＋达芬奇","CarPlay＋原厂仪表"};
    private TextView status, progressText, device;
    private ScrollView scroll;
    private ProgressBar progressBar;
    private CheckBox root, apks;
    private Button startButton, stopButton, markButton, skipButton;
    private Button downloadButton, usbButton, appButton, pickerButton, rebuildButton;
    private final Handler ui=new Handler();
    private Session shown;
    private static boolean initialized;
    private enum Target { DOWNLOAD, USB, APP, PICKER }
    private static Target pending;

    static void progress(String phase,int percent){ Session.update(null,phase,percent); }
    static void verifying(){ Session.update(Step.VERIFYING,"校验报告目录与清单",-1); }
    static void syncProgress(String phase,int percent){Session.update(Step.SYNCING,phase,percent);}
    static void checkExportProgress(String phase,int percent){Session.update(Step.EXPORT_VERIFYING,phase,percent);}
    static int scaled(long done,long total,int from,int to){return total<=0?to:from+(int)Math.min(to-from,done*(to-from)/total);}
    static String amount(long n){return String.format(Locale.US,"%.1f MiB",n/(double)MIB);}

    private final Runnable refresh=new Runnable(){
        public void run(){render();ui.postDelayed(this,200);}
    };
    private void render(){
        Session s=Session.current;
        if(shown==s)return;
        if(shown==null||shown.step!=s.step)device.setText("ClusterProbe R04    Android "+Build.VERSION.RELEASE+
                " / API "+Build.VERSION.SDK_INT+"    内部可用 "+amount(getFilesDir().getUsableSpace()));
        if(shown!=null&&shown.step!=s.step&&!s.busy())scroll.scrollTo(0,0);
        shown=s;
        progressText.setText(s.message+(s.percent<0?"":"   "+s.percent+"%"));
        progressBar.setVisibility(s.busy()||s.percent>=0?android.view.View.VISIBLE:android.view.View.GONE);
        progressBar.setIndeterminate(s.percent<0);
        if(s.percent>=0)progressBar.setProgress(s.percent);
        startButton.setEnabled(!s.busy());
        stopButton.setEnabled(s.active());
        markButton.setEnabled(s.step==Step.COLLECTING);
        skipButton.setEnabled(markButton.isEnabled());
        root.setEnabled(!s.busy());apks.setEnabled(!s.busy());
        for(Button b:new Button[]{usbButton,downloadButton,pickerButton,appButton})b.setEnabled(s.canSave());
        rebuildButton.setEnabled(!s.busy()&&s.directory!=null);
        status.setText((s.step==Step.ERROR?s.message+"\n":"")+s.summary+
                (s.destination.isEmpty()?"":"\n"+s.destination));
        status.setVisibility(status.length()==0?android.view.View.GONE:android.view.View.VISIBLE);
    }
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);page.setPadding(12,4,12,4);setContentView(page);
        device=label(page,"",15);
        progressText=label(page,"",17);progressText.setMaxLines(2);
        progressBar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);page.addView(progressBar,new LinearLayout.LayoutParams(-1,-2));
        scroll=new ScrollView(this);
        page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout body=new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL);scroll.addView(body);
        status=label(body,"",15);status.setTextIsSelectable(true);
        LinearLayout row=row(body);
        startButton=button(row,"开始完整采集",v->{
            if(Session.current.busy())return;
            new AlertDialog.Builder(this).setTitle("请停车后操作")
                .setMessage("本次将建立新报告，旧数据保留。只读诊断，不联网、不控制显示或 CAN。日志、应用清单和安装包可能含敏感或厂商信息，分享前请审查报告。"+
                        (root.isChecked()?"\n将请求使用已有 Root，仅作只读诊断。":""))
                .setNegativeButton("取消",null).setPositiveButton("开始",(d,w)->startProbe(root.isChecked(),apks.isChecked())).show();
        });
        markButton=button(row,"标记当前工况",v->selectStage(false));
        skipButton=button(row,"工况不可用",v->selectStage(true));
        stopButton=button(row,"结束采集并整理报告",v->requestStop());
        row=row(body);
        usbButton=button(row,"保存到 U 盘",v->export(Target.USB));
        downloadButton=button(row,"保存到 Download 文件夹",v->export(Target.DOWNLOAD));
        rebuildButton=button(row,"重新整理最近报告",v->rebuild());
        apks=new CheckBox(this);apks.setText("推荐导出相关仪表、导航、CarPlay 和厂商 APK（最多 120 MiB）");apks.setChecked(true);
        root=new CheckBox(this);root.setText("使用已有 Root 增强只读诊断（可选，拒绝后继续）");
        apks.setId(1101);root.setId(1102);body.addView(apks);body.addView(root);
        label(body,"停车采集。等静态采集结束，切换并标记四种工况，每段约 60 秒。可在通知栏标记，也可返回此页操作。\n"+
                "① 原厂导航 → ② 达芬奇动态仪表 → ③ CarPlay＋达芬奇 → ④ CarPlay＋原厂仪表。结束后自动整理。",15);
        row=row(body);
        appButton=button(row,"备用：应用外部目录",v->export(Target.APP));
        pickerButton=button(row,"其他位置（系统选择器）",v->export(Target.PICKER));
        if(Build.VERSION.SDK_INT<19)pickerButton.setVisibility(android.view.View.GONE);
        if(!initialized){initialized=true;restoreLatest();}
        render();
    }
    private TextView label(LinearLayout parent,String text,int size){
        TextView t=new TextView(this);t.setTextSize(size);t.setText(text);parent.addView(t);return t;
    }
    private LinearLayout row(LinearLayout parent){LinearLayout l=new LinearLayout(this);parent.addView(l);return l;}
    private Button button(LinearLayout l,String name,android.view.View.OnClickListener cb){
        Button b=new Button(this);b.setTextSize(15);b.setText(name);b.setOnClickListener(cb);
        l.addView(b,new LinearLayout.LayoutParams(0,-2,1));return b;
    }
    @Override protected void onResume(){super.onResume();ui.post(refresh);}
    @Override protected void onPause(){ui.removeCallbacks(refresh);super.onPause();}
    private void selectStage(boolean unavailable){
        if(Session.current.step!=Step.COLLECTING)return;
        new AlertDialog.Builder(this).setTitle(unavailable?"选择不可用的工况":"标记已切换的工况").setItems(STAGES,(d,w)->{
            if(!unavailable)mark(w,null);
            else new AlertDialog.Builder(this).setTitle("记录不可用原因").setItems(
                new String[]{"设备不支持","应用未安装或无法启动","当前无法连接或切换"},
                (dialog,index)->mark(w,((AlertDialog)dialog).getListView().getItemAtPosition(index).toString())).show();
        }).show();
    }
    void mark(int n,String reason){
        if(Session.current.step==Step.COLLECTING)startService(new Intent(this,Probe.class).setAction("mark")
            .putExtra("marker",STAGES[n]).putExtra("unavailable",reason));
    }
    void startProbe(boolean r,boolean a){
        if(!Session.beginCapture())return;
        render();
        Intent i=new Intent(this,Probe.class).setAction("start").putExtra("root",r).putExtra("apks",a);
        try{if(Build.VERSION.SDK_INT>=26)Modern26.start(this,i);else startService(i);}
        catch(Exception e){Session.failed("无法启动服务："+e,false);}
    }
    void requestStop(){
        if(!Session.stop())return;
        render();
        try{startService(new Intent(this,Probe.class).setAction("stop"));}
        catch(Exception e){Session.update(Step.COLLECTING,"结束请求失败，请重试："+e,-1);}
    }
    private void restoreLatest(){
        File dir=latestSession(getFilesDir());
        if(dir==null)return;
        Session.preparing(dir,true);
        if(!report(dir).isFile()||pendingPack(dir).exists()){
            Session.failed("上次采集或整理中断，请重新整理最近报告",false);return;
        }
        new Thread(()->{
            try{verifyZip(report(dir),true,0,99); Session.ready(dir,summary(dir));}
            catch(Exception ex){Session.failed("报告复核失败，请重新整理："+ex,false);}
        },"probe-restore").start();
    }
    private static String summary(File dir)throws IOException{
        File zip=report(dir);
        String info="部分数据 · 具体限制见 coverage.txt";
        try(BufferedReader r=new BufferedReader(new InputStreamReader(new FileInputStream(new File(dir,"coverage.txt")),UTF8))){
            String line;while((line=r.readLine())!=null)if(line.startsWith("summary="))info=line.substring(8);
        }
        return zip.getName()+" · "+zip.length()+" 字节\n"+info;
    }
    void rebuild(){
        Session s=Session.current;
        if(s.busy()||s.directory==null)return;
        File dir=s.directory;
        Session.preparing(dir,false);render();
        new Thread(()->{
            try{pack(dir,true);Session.ready(dir,summary(dir));}
            catch(Exception ex){Session.failed("整理失败，原始数据保留："+ex,false);}
        },"probe-rebuild").start();
    }
    private void export(Target target){
        if(!Session.current.canSave())return;
        if(target==Target.PICKER||(target==Target.DOWNLOAD&&Build.VERSION.SDK_INT>=29)){
            if(!Session.reserve(Step.PICKER,"等待选择位置。请新建文件，勿覆盖已有报告"))return;
            Intent i=new Intent("android.intent.action.CREATE_DOCUMENT").addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip").putExtra(Intent.EXTRA_TITLE,"ClusterProbe-R04-"+System.currentTimeMillis()+".zip");
            try{startActivityForResult(i,10);}catch(Exception e){Session.failed("系统选择器不可用，请换保存位置："+e,true);}
        }else if(Build.VERSION.SDK_INT>=23&&Build.VERSION.SDK_INT<=28&&target!=Target.APP&&!Modern23.hasStorage(this)){
            if(!Session.reserve(Step.PERMISSION,"等待存储权限"))return;
            pending=target;
            try{Modern23.requestStorage(this);}catch(Exception e){Session.failed("无法申请权限："+e,true);}
        }else if(Session.reserve(Step.EXPORTING,"检查源报告"))performExport(target,null);
        render();
    }
    @android.annotation.TargetApi(23) @Override public void onRequestPermissionsResult(int r,String[] p,int[] grants){
        super.onRequestPermissionsResult(r,p,grants);
        if(r!=20||Session.current.step!=Step.PERMISSION)return;
        if(grants.length>0&&grants[0]==PackageManager.PERMISSION_GRANTED&&pending!=null)performExport(pending,null);
        else Session.failed("存储权限被拒绝，可以选择备用位置",true);
        pending=null;
    }
    @Override protected void onActivityResult(int req,int result,Intent data){
        super.onActivityResult(req,result,data);
        if(req!=10||Session.current.step!=Step.PICKER)return;
        if(result!=RESULT_OK||data==null||data.getData()==null)Session.failed("已取消选择，可重新保存",true);
        else performExport(Target.PICKER,data.getData());
    }
    private void performExport(Target target,android.net.Uri uri){
        Session.update(Step.EXPORTING,"正在校验源报告",0);
        final Context context=getApplicationContext();
        File src=report(Session.current.directory);
        new Thread(()->{
            boolean valid=false;
            try{
                verifyZip(src,true,0,10);
                String hash=Storage.hash(src,10,15,"计算源报告 SHA256");
                long length=src.length();
                valid=true;
                Session.update(Step.EXPORTING,"检查目标位置",15);
                String dest;
                if(target==Target.USB)dest=Storage.saveUsb(src,hash);
                else if(target==Target.PICKER)dest=saveDocument(context.getContentResolver(),uri,src,hash);
                else{
                    if(!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState()))throw new IOException("外部存储未挂载或只读");
                    File folder=target==Target.APP?context.getExternalFilesDir(null):
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if(folder==null)throw new IOException("无法取得保存目录");
                    dest=Storage.saveVerified(src,folder,hash);
                }
                Session.success(dest,length,hash);
            }catch(Exception ex){
                Session.failed((valid?"保存失败，原始数据保留，可换位置重试：":"源报告异常，请重新整理：")+ex,valid);
                android.util.Log.e("ClusterProbe","Export failed",ex);
            }
        },"probe-export").start();
    }
    private static String saveDocument(ContentResolver resolver,android.net.Uri uri,File src,String expected)throws Exception{
        // Only fill an empty file returned by CREATE_DOCUMENT. A provider may ignore the title.
        try(ParcelFileDescriptor empty=resolver.openFileDescriptor(uri,"r")){
            if(empty==null||empty.getStatSize()!=0)throw new IOException("无法确认是空白新文件，请新建文件或改用直接保存");
        }
        ParcelFileDescriptor pfd=resolver.openFileDescriptor(uri,"w");
        if(pfd==null)throw new IOException("保存位置不可写");
        try(FileOutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(pfd);InputStream in=new FileInputStream(src)){
            copyProgress(in,out,src.length(),15,63,"写入所选位置");
            syncProgress("正在同步文件，请勿拔盘",-1);out.flush();out.getFD().sync();
        }
        try(InputStream in=resolver.openInputStream(uri)){
            if(in==null||!Storage.hash(in,src.length(),63,99,"重读所选位置").equals(expected))
                throw new IOException("目标字节或 SHA256 不匹配");
        }
        return uri.toString()+"\n文件已同步并复读，选择器不提供目录同步保证";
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
    static String digestStream(InputStream in)throws Exception{
        MessageDigest md=MessageDigest.getInstance("SHA-256");byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)md.update(b,0,n);return hex(md.digest());
    }
    static String digest(File file)throws Exception{try(InputStream in=new FileInputStream(file)){return digestStream(in);}}
    static File latestSession(File parent){
        File pointer=new File(parent,"latest-session.txt");
        File pendingFile=new File(parent,"latest-session.pending");
        if(pendingFile.isFile())pointer=pendingFile;
        if(pointer.isFile()){
            try(BufferedReader r=new BufferedReader(new InputStreamReader(new FileInputStream(pointer),UTF8))){
                String name=r.readLine();
                if(name!=null&&name.matches("session-[0-9]+")){
                    File dir=new File(parent,name);if(dir.isDirectory())return dir;
                }
            }catch(IOException ignored){}
        }
        File[] dirs=parent.listFiles();File best=null;
        if(dirs!=null)for(File f:dirs)if(f.isDirectory()&&f.getName().matches("session-[0-9]+")
                &&(best==null||f.lastModified()>best.lastModified()))best=f;
        return best;
    }
    private static void commitText(File target,String contents)throws IOException{
        try(FileOutputStream stream=new FileOutputStream(target)){
            stream.write(contents.getBytes(UTF8));stream.flush();stream.getFD().sync();
        }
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
    static File pendingPack(File dir){return new File(dir.getParentFile(),dir.getName()+".packing");}
    static File pack(File dir,boolean recovery)throws Exception{
        File marker=pendingPack(dir);
        commitText(marker,"pending\n");
        File result=ReportZip.pack(dir,recovery);
        if(!marker.delete())throw new IOException("无法完成报告状态记录");
        return result;
    }
    static void verifyZip(File f,boolean show,int from,int to)throws Exception{
        ReportZip.verifyZip(f,show,from,to);
    }
    static void syncDirectory(File dir)throws Exception{Storage.syncDirectory(dir);}
    @android.annotation.TargetApi(20) static class Modern20 {static void append(Display d,StringBuilder b){b.append(" state=").append(d.getState());}}
    @android.annotation.TargetApi(21) static class Modern21 {static String abis(){return Arrays.toString(Build.SUPPORTED_ABIS);}static String[] splits(ApplicationInfo a){return a.splitSourceDirs;}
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
        private ScheduledExecutorService dynamic;
        private ExecutorService statics;
        private File dir;
        private DisplayManager dm;
        private volatile boolean useRoot,finishing;
        private boolean copyApks,rootRequested;
        private long begin,lastDisplayEvent;
        private volatile long readyTime;
        private int seq,period,snapshots,packagesSeen,apkCount,apkSkipped;
        private volatile String completed, failure;
        private final Object logLock=new Object();
        private final Set<String> requested=new LinkedHashSet<>();
        private final Map<String,String> skipped=new LinkedHashMap<>();
        private final Map<String,Integer> captured=new LinkedHashMap<>();
        private final Set<String> limits=Collections.synchronizedSet(new LinkedHashSet<String>());
        private static final Pattern CANDIDATE=Pattern.compile("honda|caska|davinci|da.vinci|达芬奇|carplay|car.play|cluster|instrument|navigation|autohack|hondahack|仪表|卡仕达|andromeda|lvds|carservice|car.service|canbus|can.bus|autokit|zlink|tlink|automotive|mirrorlink|androidauto|carlink|easyconnect|car.link|da.fen.qi|dfq|mitsubishi|clarion|microntek|com[.]syu|com[.]ts[.]|hmi|vehicle|车机|互联|导航|投屏|车况",Pattern.CASE_INSENSITIVE);
        private static final Pattern DISPLAY=Pattern.compile("display|cluster|instrument|hdmi|lvds|carplay|davinci|honda|caska|presentation|navigation|surfaceflinger|graphics|lcd|hwc|mcurrentfocus|mfocusedapp|mresumedactivity|mowneruid|mownerpackage|window #[0-9]+|permission denial|permission denied|not found|unknown option|not supported|^exit=|^ERROR|^truncated=",Pattern.CASE_INSENSITIVE);
        private static final Pattern SENSITIVE=Pattern.compile(
            "serial\\b|serialno|serial number|hardware id|android_id|password|passwd|token|cookie|authorization|macaddr|account[=:]|email[=:]|latitude|longitude|destination|phone number|目的地|经纬度|终点|[a-z]+://|[\\w.+-]+@[\\w.-]+\\.[a-z]+|(?:[0-9a-f]{2}:){5}[0-9a-f]{2}|\\b-?\\d{1,3}\\.\\d{4,}[^0-9]+-?\\d{1,3}\\.\\d{4,}",Pattern.CASE_INSENSITIVE);
        @Override public IBinder onBind(Intent i){return null;}
        @Override public int onStartCommand(Intent i,int flags,int id){
            String action=i==null?"":i.getAction();
            if("start".equals(action)&&dir==null&&Session.current.directory==null&&
                    (Session.current.step==Step.INITIALIZING||Session.current.step==Step.STOPPING)){
                begin=SystemClock.elapsedRealtime();
                copyApks=i.getBooleanExtra("apks",false);rootRequested=i.getBooleanExtra("root",false);
                try{
                    notification();
                    File parent=getFilesDir();
                    File fresh=new File(parent,"session-"+System.currentTimeMillis());
                    if(!fresh.mkdir())throw new IOException("无法创建新采集目录");
                    dir=fresh;Session.started(dir);
                    File pendingFile=new File(parent,"latest-session.pending");
                    commitText(pendingFile,dir.getName()+"\n");
                    if(!pendingFile.renameTo(new File(parent,"latest-session.txt")))throw new IOException("无法登记新采集");
                    write("README.txt","R04 read-only diagnostics. No network, CAN, display ownership or system changes. Times: wall ms and elapsed ms. Missing, denied, empty and truncated data are inconclusive. Review before sharing.\n");
                    event("start SDK="+Build.VERSION.SDK_INT);
                    if(dir.getUsableSpace()<16*MIB)limit("内部空间偏低");
                    dynamic=Executors.newSingleThreadScheduledExecutor();
                    statics=Executors.newSingleThreadExecutor();
                    dm=(DisplayManager)getSystemService(DISPLAY_SERVICE);
                    if(dm==null)limit("DisplayManager unavailable");
                    else dm.registerDisplayListener(this,new Handler(Looper.getMainLooper()));
                    dynamic.execute(()->snapshot("initial",true,null));
                    statics.execute(()->init(rootRequested));
                    dynamic.scheduleWithFixedDelay(()->{
                        if(finishing)return;
                        snapshot("periodic",++period%3==0,null);
                        long now=SystemClock.elapsedRealtime();
                        if((readyTime>0&&now-readyTime>=900000)||now-begin>=1800000)
                            new Handler(Looper.getMainLooper()).post(this::finish);
                    },10,10,TimeUnit.SECONDS);
                }catch(Exception e){
                    failure="启动失败："+e;event(failure);finishing=true;stopForeground(true);stopSelf();
                }
            }else if("mark".equals(action)&&!finishing&&dynamic!=null&&Session.current.step==Step.COLLECTING){
                String label=i.getStringExtra("marker");
                if(label==null)label=nextStage();
                if(label!=null&&Arrays.asList(STAGES).contains(label)){
                    final String stage=label;
                    String reason=i.getStringExtra("unavailable");
                    requested.add(stage);
                    long when=SystemClock.elapsedRealtime();
                    if(reason==null){
                        skipped.remove(stage);
                        event("marker-request "+stage+" elapsed="+when);
                        dynamic.execute(()->snapshot("marker "+stage+" requested="+when,true,stage));
                    }else{
                        skipped.put(stage,reason);event("unavailable "+stage+" reason="+reason);
                    }
                    Session.collecting((reason==null?"已请求快照：":"不可用：")+stage+" · 已标记 "+requested.size()+"/4");
                    notification();
                }
            }else if("stop".equals(action)&&dynamic!=null){finish();}
            else if(dir==null){stopSelf(id);}
            return START_NOT_STICKY;
        }
        private String nextStage(){for(String s:STAGES)if(!requested.contains(s))return s;return null;}
        private void notification(){
            Notification.Builder n=Build.VERSION.SDK_INT>=26?Modern26.notification(this):new Notification.Builder(this);
            int flags=PendingIntent.FLAG_UPDATE_CURRENT;if(Build.VERSION.SDK_INT>=23)flags|=PendingIntent.FLAG_IMMUTABLE;
            PendingIntent open=PendingIntent.getActivity(this,1,new Intent(this,MainActivity.class),flags);
            PendingIntent mark=PendingIntent.getService(this,2,new Intent(this,Probe.class).setAction("mark"),flags);
            PendingIntent stop=PendingIntent.getService(this,3,new Intent(this,Probe.class).setAction("stop"),flags);
            boolean active=Session.current.step==Step.COLLECTING;
            String next=nextStage();
            n.setSmallIcon(android.R.drawable.ic_menu_info_details).setContentTitle("ClusterProbe 后台诊断")
              .setContentText(finishing?"正在停止并整理报告":!active?"正在采集静态数据":next==null?"已标记四种工况，完成后请结束":"下一项："+next)
              .setOngoing(true).setContentIntent(open);
            if(active&&next!=null)n.addAction(android.R.drawable.ic_menu_edit,"标记 "+next,mark);
            if(!finishing)n.addAction(android.R.drawable.ic_menu_close_clear_cancel,"结束",stop);
            startForeground(108,n.build());
        }
        static boolean rootGranted(String result){
            return result.startsWith("exit=0\n")&&Pattern.compile("(?m)^uid=0(?:\\b|$)").matcher(result).find();
        }
        private void init(boolean wantRoot){
            try{
                Session.scan("正在读取系统、固件与存储信息");
                String[] props={"ro.product.manufacturer","ro.product.brand","ro.product.model","ro.product.device","ro.product.board","ro.board.platform","ro.hardware","ro.build.version.release","ro.build.version.sdk","ro.build.version.incremental","ro.build.display.id","ro.build.fingerprint","ro.build.type","ro.build.tags","ro.product.cpu.abi","ro.product.cpu.abilist","ro.boot.hardware"};
                StringBuilder hw=new StringBuilder("SDK="+Build.VERSION.SDK_INT+"\nrelease="+Build.VERSION.RELEASE+"\nmanufacturer="+Build.MANUFACTURER+"\nmodel="+Build.MODEL+"\nABIs="+(Build.VERSION.SDK_INT>=21?Modern21.abis():Build.CPU_ABI+","+Build.CPU_ABI2)+"\n");
                ActivityManager.MemoryInfo mi=new ActivityManager.MemoryInfo();ActivityManager am=(ActivityManager)getSystemService(ACTIVITY_SERVICE);if(am!=null){am.getMemoryInfo(mi);hw.append("RAM=").append(mi.totalMem).append("\n");}
                hw.append("board=").append(Build.BOARD).append("\nhardware=").append(Build.HARDWARE).append("\nfingerprint=").append(Build.FINGERPRINT).append("\nusableStorage=").append(dir.getUsableSpace()).append("\n");
                String allProps=command("getprop",false,5000);for(String p:props)for(String line:allProps.split("\n"))if(line.startsWith("["+p+"]"))hw.append(line).append("\n");
                write("hardware.txt",hw.toString());
                Session.scan(wantRoot?"正在检查已有 Root 授权":"正在读取显示服务");
                String id=wantRoot?command("id",true,10000):"not requested";
                useRoot=wantRoot&&rootGranted(id);
                write("root-status.txt",wantRoot?"requested=true\ngranted="+useRoot+"\n"+
                    (id.startsWith("exit=")?id.split("\n",2)[0]:"ERROR unavailable")+"\ntruncated="+id.contains("truncated=true")+"\n":"not requested\n");
                event("root requested="+wantRoot+" granted="+useRoot);
                if(wantRoot&&!useRoot)limit("Root 未授权，使用普通权限");
                Session.scan("正在检查系统服务、CPU 和显示设备节点");
                capture("services","service list",false);
                capture("packages_system","pm list packages -s -f",false);
                capture("display_sysfs","ls -l /sys/class/drm /sys/class/graphics /dev/graphics /sys/class/switch",false);
                capture("cpu","cat /proc/cpuinfo",true);capture("memory","cat /proc/meminfo",false);
                capture("vendor_framework","ls -l /system/framework /vendor/framework /system/lib/hw /vendor/lib/hw",false);
                write("display_properties.txt",filter(allProps,DISPLAY,1000));
                Session.scan("正在读取显示、窗口焦点与服务归属");
                write("surface_displays.txt",filter(read("dumpsys SurfaceFlinger --display-id",5000),DISPLAY,1000));
                write("surface_flinger_filtered.txt",filter(read("dumpsys SurfaceFlinger",5000),DISPLAY,800));
                capture("hardware_display_service","dumpsys hdmi_control",true);
                write("window_displays.txt",filter(read("dumpsys window displays",5000),DISPLAY,1000));
                write("active_services_filtered.txt",filter(read("dumpsys activity services",5000),DISPLAY,1200));
                inventory();
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("static capture interrupted");
                write("static-complete.txt","Static pass finished. See inventory and command exit/coverage records.\n");
            }catch(Exception e){limit("静态采集异常");event("static failed "+e);write("static-error.txt",e.toString());}
            finally{
                event("static finished");
                readyTime=SystemClock.elapsedRealtime();
                new Handler(Looper.getMainLooper()).post(()->{
                    if(!finishing&&Session.current.active()&&dir.equals(Session.current.directory)){
                        Session.collecting((new File(dir,"static-complete.txt").isFile()?"静态采集结束":"静态采集部分失败")+"，请依次切换并标记四种工况");
                        notification();
                    }
                });
            }
        }
        private void inventory(){
            PackageManager pm=getPackageManager();StringBuilder all=new StringBuilder();ArrayList<PackageInfo> candidates=new ArrayList<>();Map<String,Integer> scores=new HashMap<>();
            long usable=dir.getUsableSpace();long left=Math.min(120*MIB,Math.max(0,(usable-48*MIB)/2));
            event("APK budget bytes="+left+" free="+usable);
            Session.scan("正在获取可见应用清单");
            List<PackageInfo> packages=pm.getInstalledPackages(0);
            for(PackageInfo p:packages){
                Session.scan("读取应用与组件 "+(++packagesSeen)+"/"+packages.size());
                if(Thread.currentThread().isInterrupted())break;
                try{
                    ApplicationInfo ai=p.applicationInfo;if(ai==null){limit("部分应用缺少元数据");event("no application info "+p.packageName);continue;}String name=p.packageName,label=String.valueOf(pm.getApplicationLabel(ai));boolean sys=(ai.flags&ApplicationInfo.FLAG_SYSTEM)!=0;
                    all.append(name).append(" | ").append(label).append(" | ").append(p.versionName).append(" | system=").append(sys).append(" | ").append(ai.sourceDir).append("\n");
                    PackageInfo detail=pm.getPackageInfo(name,PackageManager.GET_ACTIVITIES|PackageManager.GET_SERVICES|PackageManager.GET_RECEIVERS|PackageManager.GET_PROVIDERS|PackageManager.GET_PERMISSIONS);
                    StringBuilder s=new StringBuilder(name+"\nlabel="+label+"\nversion="+p.versionName+"\nsource="+ai.sourceDir+"\nflags="+ai.flags+"\nversionCode="+p.versionCode+"\nsplits="+(Build.VERSION.SDK_INT>=21?Arrays.toString(Modern21.splits(ai)):"unsupported")+"\nrequestedPermissions="+Arrays.toString(detail.requestedPermissions)+"\n");
                    if(detail.activities!=null)for(ActivityInfo x:detail.activities)s.append("activity ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(detail.services!=null)for(ServiceInfo x:detail.services)s.append("service ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(detail.receivers!=null)for(ActivityInfo x:detail.receivers)s.append("receiver ").append(x.name).append(" exported=").append(x.exported).append(" permission=").append(x.permission).append("\n");
                    if(detail.providers!=null)for(ProviderInfo x:detail.providers)s.append("provider ").append(x.name).append(" authority=").append(x.authority).append(" exported=").append(x.exported).append("\n");
                    write("packages/"+name+".txt",s.toString());
                    if(name.equals(getPackageName())||name.equals("io.github.qizhi.clusterprobe"))continue;
                    boolean match=CANDIDATE.matcher(name+" "+label+" "+s).find();
                    boolean vendorDisplay=sys&&isVendorPackage(name)&&DISPLAY.matcher(s).find();
                    if(match||vendorDisplay){candidates.add(p);scores.put(name,match?Math.max(2,priority(p)):0);}
                    else if(copyApks&&sys&&isVendorPackage(name))event("OEM APK excluded: no vehicle or display metadata "+name);
                }catch(Exception e){limit("部分应用元数据受限");event("package metadata failed "+p.packageName+" "+e);}
            }
            write("packages_inventory.txt",all.toString());event("packages="+packages.size()+" candidates="+candidates.size());
            if(!copyApks){event("APK export not requested");return;}
            Collections.sort(candidates,(a,b)->scores.get(b.packageName)-scores.get(a.packageName));
            int current=0;
            for(PackageInfo p:candidates){
                Session.scan("正在导出相关 APK "+(++current)+"/"+candidates.size()+" · "+p.packageName);
                if(Thread.currentThread().isInterrupted())break;ApplicationInfo ai=p.applicationInfo;
                ArrayList<String> paths=new ArrayList<>();paths.add(ai.sourceDir);if(Build.VERSION.SDK_INT>=21){String[] splits=Modern21.splits(ai);if(splits!=null)paths.addAll(Arrays.asList(splits));}
                for(int idx=0;idx<paths.size();idx++){
                    if(Thread.currentThread().isInterrupted())break;
                    if(paths.get(idx)==null){skipApk("missing APK path "+p.packageName+" "+idx);continue;}
                    File src=new File(paths.get(idx));File dst=new File(dir,"apks/"+p.packageName+"/"+idx+".apk");
                    boolean normal=src.isFile()&&src.canRead();
                    long limit=Math.min(left,Math.max(0,(dir.getUsableSpace()-48*MIB)/2));
                    if(limit<=0||src.length()>limit){skipApk("APK budget/storage skip "+p.packageName+" "+idx+" bytes="+src.length());continue;}
                    if(!normal&&!useRoot){skipApk("APK unreadable "+p.packageName+" "+idx);continue;}
                    // Never include a half-written APK when recovering a killed process.
                    File staging=null;
                    try{
                        dst.getParentFile().mkdirs();long size;
                        staging=File.createTempFile("apk-", ".part",getCacheDir());
                        if(normal){
                            long original=src.length();
                            try(InputStream in=new FileInputStream(src);OutputStream out=new FileOutputStream(staging)){size=copy(in,out,limit);}
                            if(size!=original||size!=src.length())throw new IOException("APK changed while reading");
                        }
                        else size=rootCopyApk(src,staging,limit);
                        try(ZipFile z=new ZipFile(staging)){if(z.getEntry("AndroidManifest.xml")==null)throw new IOException("not an APK");}
                        if(!staging.renameTo(dst))throw new IOException("APK rename failed");
                        apkCount++;left-=size;event("APK exported "+p.packageName+" index="+idx+" bytes="+size+" root="+(!normal));
                    }catch(InterruptedException e){
                        Thread.currentThread().interrupt();skipApk("APK copy interrupted "+p.packageName+" index="+idx);
                    }catch(Exception e){skipApk("APK copy failed "+p.packageName+" index="+idx+" "+e);}
                    finally{if(staging!=null&&staging.exists()&&!staging.delete())event("APK cache cleanup failed");}
                }
            }
        }
        private void skipApk(String reason){apkSkipped++;limit("部分 APK 未导出");event(reason);}
        private long rootCopyApk(File src,File dst,long limit)throws Exception{
            // Only PackageManager-reported APK paths, no arbitrary files or privileged writes.
            String path=src.getAbsolutePath();
            if(!path.matches("^/(system|vendor|data/app|product|oem|mnt/asec|system_ext|custom)/[A-Za-z0-9_./@+=,-]+[.]apk$")||path.contains("/../")||!useRoot)throw new IOException("unsupported APK source path");
            // Pre-open the isolated cache file. A timed-out worker cannot reopen it or touch the session.
            final OutputStream sink=new FileOutputStream(dst);
            final java.lang.Process p;
            try{p=new ProcessBuilder("su","-c","cat '"+path+"' 2>/dev/null").start();}
            catch(IOException|RuntimeException e){sink.close();throw e;}
            FutureTask<Long> task=new FutureTask<>(()->{try(InputStream in=p.getInputStream()){return copy(in,sink,limit);}});
            Thread worker=new Thread(task);worker.setDaemon(true);worker.start();
            try{
                long size=task.get(60,TimeUnit.SECONDS);
                long deadline=SystemClock.elapsedRealtime()+2000;Integer code=null;
                while(SystemClock.elapsedRealtime()<deadline){try{code=p.exitValue();break;}catch(IllegalThreadStateException e){Thread.sleep(50);}}
                if(code==null||code!=0||size<=0)throw new IOException("root APK read failed");
                return size;
            }finally{
                task.cancel(true);p.destroy();
                try{p.getInputStream().close();}catch(IOException ignored){}
                sink.close();
                worker.join(1500);
                if(worker.isAlive())throw new IOException("Root APK reader timed out");
            }
        }
        private boolean isVendorPackage(String name){
            return !name.equals("android")&&!name.startsWith("com.android.")&&!name.startsWith("com.google.")&&!name.startsWith("com.qualcomm.")&&!name.startsWith("com.mediatek.");
        }
        private int priority(PackageInfo p){
            String n=p.packageName.toLowerCase(Locale.US);if(n.contains("davinci")||n.contains("dfq")||n.contains("honda")||n.contains("caska")||n.contains("cluster"))return 3;
            if(n.contains("carplay")||n.contains("autokit")||n.contains("zlink")||n.contains("tlink"))return 2;return 1;
        }
        private void snapshot(String tag,boolean deep,String stage){
            if(dir==null)return;int n=++seq;String prefix=String.format(Locale.US,"snapshots/%04d-",n);
            long actual=SystemClock.elapsedRealtime();
            boolean ok=false;
            try{
                StringBuilder b=new StringBuilder("wall="+System.currentTimeMillis()+" elapsed="+actual+" marker="+tag+"\n");
                if(dm!=null){Set<Integer> presentations=new HashSet<>();for(Display d:dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION))presentations.add(d.getDisplayId());
                    Display[] displays=dm.getDisplays();
                    if(displays.length==0)limit("未取得可见显示设备");
                    for(Display d:displays){
                        Point size=new Point(),real=new Point();d.getSize(size);d.getRealSize(real);DisplayMetrics m=new DisplayMetrics();d.getRealMetrics(m);
                        b.append("id=").append(d.getDisplayId()).append(" name=").append(d.getName()).append(" valid=").append(d.isValid()).append(" flags=").append(d.getFlags()).append(" presentation=").append(presentations.contains(d.getDisplayId())).append(" size=").append(size).append(" real=").append(real).append(" density=").append(m.densityDpi).append(" hz=").append(d.getRefreshRate()).append(" rotation=").append(d.getRotation());
                        if(Build.VERSION.SDK_INT>=20)Modern20.append(d,b);if(Build.VERSION.SDK_INT>=23)Modern23.append(d,b);b.append("\n");
                    }
                }else b.append("DisplayManager unavailable\n");
                ok=write(prefix+"display.txt",b.toString())&&dm!=null&&b.indexOf("id=")>=0;
                if(ok)snapshots++;
                event("snapshot "+n+" "+tag+" actual="+actual+" display-ok="+ok);
            }catch(Exception e){limit("显示快照失败");event("display snapshot error "+e);write(prefix+"display-error.txt",e.toString());}
            if(deep){
                write(prefix+"dumpsys-display.txt",filter(read("dumpsys display",4500),null,3000));
                write(prefix+"window-filtered.txt",filter(read("dumpsys window windows",4500),DISPLAY,700));
                write(prefix+"activity-filtered.txt",filter(read("dumpsys activity activities",4500),DISPLAY,700));
                write(prefix+"system-display-log.txt",filter(read("logcat -d -t 1600 -v brief DisplayManagerService:V LocalDisplayAdapter:V OverlayDisplayAdapter:V VirtualDisplayAdapter:V SurfaceFlinger:V HDMIControlService:V HdmiControlService:V '*:S'",4500),null,1200));
            }
            if(stage!=null){
                if(ok)captured.put(stage,(captured.containsKey(stage)?captured.get(stage):0)+1);
                event("marker-result "+stage+" snapshot="+n+" actual="+actual+" available="+ok);
            }
            if(!finishing&&readyTime>0&&Session.current.step==Step.COLLECTING)
                Session.collecting("采集中 · 工况快照 "+captured.size()+"/4 · 共 "+snapshots+" 组快照，切换后请标记");
        }
        private String filter(String raw,Pattern allow,int max){
            StringBuilder out=new StringBuilder();int n=0;
            for(String line:raw.split("\n")){
                if(SENSITIVE.matcher(line).find())continue;
                if(allow==null||allow.matcher(line).find()||line.startsWith("exit=")||line.startsWith("ERROR")||line.startsWith("truncated=")){if(n++>=max){limit("部分输出达到行数限制");out.append("[line limit reached]\n");break;}out.append(line).append("\n");}
            }
            if(n<=2){out.append("[no matching output]\n");limit("部分命令没有匹配数据");}return out.toString();
        }
        private String read(String cmd,long timeout){
            boolean r=useRoot;String out=command(cmd,r,timeout);
            if(r&&(!out.startsWith("exit=0\n")||out.contains("Permission denied")||out.contains("Permission Denial")||out.contains("not allowed"))){
                event("privileged read failed "+cmd);out+="\n[unprivileged fallback]\n"+command(cmd,false,timeout);
            }
            return out;
        }
        private void capture(String name,String cmd,boolean sanitize){String out=read(cmd,5000);write(name+".txt",filter(out,null,sanitize?2000:8000));}
        private String command(String cmd,boolean privileged,long timeout){
            String out=execute(cmd,privileged,timeout);
            String lower=out.toLowerCase(Locale.US);
            String reason=out.startsWith("exit=TIMEOUT\n")?"超时":lower.contains("permission denied")||
                    lower.contains("permission denial")||lower.contains("not allowed")?"权限不足":
                    !out.startsWith("exit=0\n")?"命令失败或不支持":lower.contains("truncated=true")?"输出截断":
                    lower.contains("[no output]")?"命令无输出":lower.contains("unknown option")||
                    lower.contains("not supported")||lower.contains("can't find service")?"接口不支持":"";
            if(!reason.isEmpty()){
                limit(reason);
                event("command="+cmd+" root="+privileged+" result="+reason+" "+out.split("\n",2)[0]);
            }
            return out;
        }
        private String execute(String cmd,boolean privileged,long timeout){
            if(Thread.currentThread().isInterrupted())return "ERROR interrupted\n";
            final ByteArrayOutputStream bytes=new ByteArrayOutputStream();final boolean[] truncated={false};java.lang.Process p=null;
            try{
                p=new ProcessBuilder(privileged?new String[]{"su","-c",cmd}:new String[]{"/system/bin/sh","-c",cmd}).redirectErrorStream(true).start();
                final java.lang.Process child=p;Thread reader=new Thread(()->{try(InputStream in=child.getInputStream()){byte[] a=new byte[4096];int k;while((k=in.read(a))!=-1){int keep=Math.min(k,512*1024-bytes.size());if(keep>0)bytes.write(a,0,keep);if(keep<k)truncated[0]=true;}}catch(IOException ignored){truncated[0]=true;}});
                reader.setDaemon(true);reader.start();long end=SystemClock.elapsedRealtime()+timeout;Integer code=null;
                while(SystemClock.elapsedRealtime()<end){try{code=p.exitValue();break;}catch(IllegalThreadStateException x){Thread.sleep(50);}}
                if(code==null)p.destroy();reader.join(500);if(reader.isAlive())p.destroy();
                String body=new String(bytes.toByteArray(),UTF8);
                return "exit="+(code==null?"TIMEOUT":code)+"\ntruncated="+(truncated[0]||reader.isAlive())+"\n"+(body.trim().isEmpty()?"[no output]":body)+"\n";
            }catch(InterruptedException e){Thread.currentThread().interrupt();return "ERROR interrupted\n";}catch(Exception e){return "ERROR "+e+"\n";}finally{if(p!=null)p.destroy();}
        }
        private void limit(String reason){limits.add(reason);}
        private boolean write(String path,String text){
            if(dir==null)return false;
            try{writeFile(new File(dir,path),text);return true;}
            catch(IOException e){limit("文件写入失败");event("write failed "+path+" "+e);return false;}
        }
        private void event(String s){
            if(dir==null)return;synchronized(logLock){try(FileOutputStream out=new FileOutputStream(new File(dir,"timeline.txt"),true)){out.write((System.currentTimeMillis()+" "+SystemClock.elapsedRealtime()+" "+s+"\n").getBytes(UTF8));}catch(IOException ignored){limit("时间轴写入失败");}}
        }
        private void change(String kind,int id){
            long now=SystemClock.elapsedRealtime();if(finishing||dynamic==null)return;event(kind+" "+id+" elapsed="+now);
            if(now-lastDisplayEvent<1500)return;lastDisplayEvent=now;
            try{dynamic.execute(()->snapshot(kind+"-"+id,false,null));}catch(RejectedExecutionException ignored){}
        }
        @Override public void onDisplayAdded(int id){change("display-added",id);}
        @Override public void onDisplayRemoved(int id){change("display-removed",id);}
        @Override public void onDisplayChanged(int id){change("display-changed",id);}
        private void finish(){
            if(finishing)return;
            finishing=true;
            Session.stop();notification();
            dynamic.execute(()->{
                try{
                    snapshot("final",true,null);
                    statics.shutdown();
                    long deadline=SystemClock.elapsedRealtime()+120000;
                    while(!statics.awaitTermination(1,TimeUnit.SECONDS)&&SystemClock.elapsedRealtime()<deadline)
                        progress("等待静态采集写入结束",-1);
                    if(!statics.isTerminated()){
                        limit("静态采集收尾超时");statics.shutdownNow();
                        if(!statics.awaitTermination(10,TimeUnit.SECONDS))throw new IOException("静态任务未退出，保留原始数据");
                    }
                    event("capture ended snapshots="+snapshots+" stages="+captured);
                    writeCoverage();
                    Session.preparing(dir,false);
                    pack(dir,false);
                    completed=summary(dir);
                }catch(Exception e){
                    failure="整理失败，原始数据保留，可重新整理："+e;
                    android.util.Log.e("ClusterProbe","Finalization failed",e);
                }finally{stopForeground(true);stopSelf();dynamic.shutdown();}
            });
        }
        private void writeCoverage()throws IOException{
            boolean staticOK=new File(dir,"static-complete.txt").isFile();
            boolean hardware=new File(dir,"hardware.txt").isFile();
            boolean inventory=new File(dir,"packages_inventory.txt").isFile();
            if(!staticOK||!hardware||!inventory)limit("静态数据缺项");
            StringBuilder stages=new StringBuilder();
            for(String label:STAGES){
                int count=captured.containsKey(label)?captured.get(label):0;
                String reason=skipped.get(label);
                if(count==0||reason!=null)limit("工况缺项");
                stages.append("stage=").append(label).append(" snapshots=").append(count)
                    .append(" reason=").append(reason!=null?reason:count>0?"ok":requested.contains(label)?"snapshot failed":"not marked").append("\n");
            }
            String status=limits.isEmpty()?"COMPLETE":"PARTIAL";
            String summary=(limits.isEmpty()?"完整报告":"部分数据")+" · 工况快照 "+captured.size()+"/4 · "+
                snapshots+" 组快照 · APK "+apkCount+" 个"+(limits.isEmpty()?"":"\n限制："+limits);
            String coverage="version=R04\nstatus="+status+"\nsummary="+summary.replace("\n","  ")+
                "\nSDK="+Build.VERSION.SDK_INT+"\nhardware="+hardware+"\ninventory="+inventory+"\npackages="+packagesSeen+
                "\nsnapshots="+snapshots+"\nstatic-success="+staticOK+"\nRoot requested="+rootRequested+
                "\nRoot="+useRoot+"\nAPK export requested="+copyApks+"\nAPK copied="+apkCount+
                "\nAPK skipped="+apkSkipped+"\n"+stages+"See timeline.txt for command failures and actual snapshot times. Missing data is inconclusive.\n";
            commitText(new File(dir,"coverage.txt"),coverage);
            commitText(new File(dir,"capture-complete.txt"),"Capture stopped normally. Check status and limitations in coverage.txt.\n");
        }
        @Override public void onDestroy(){
            if(dm!=null)try{dm.unregisterDisplayListener(this);}catch(Exception ignored){}
            final ExecutorService d=dynamic,s=statics;
            boolean interrupted=!finishing;
            finishing=true;
            if(interrupted&&dir!=null){
                Session.stop();
                event("service destroyed before normal completion");
            }
            if(d!=null)d.shutdownNow();
            if(s!=null)s.shutdownNow();
            if(dir!=null||failure!=null)new Thread(()->{
                boolean interruptedWait=false;
                for(ExecutorService executor:new ExecutorService[]{d,s}){
                    if(executor==null)continue;
                    while(!executor.isTerminated()){
                        try{executor.awaitTermination(1,TimeUnit.SECONDS);}
                        catch(InterruptedException e){interruptedWait=true;}
                    }
                }
                if(completed!=null)Session.ready(dir,completed);
                else Session.failed(failure==null?"采集中断，原始数据已保留，请重新整理最近报告":failure,false);
                if(interruptedWait)Thread.currentThread().interrupt();
            },"probe-drain").start();
            super.onDestroy();
        }
    }
}
