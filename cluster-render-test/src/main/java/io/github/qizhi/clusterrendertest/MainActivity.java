package io.github.qizhi.clusterrendertest;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.Color;
import android.hardware.display.DisplayManager;
import android.os.*;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.io.*;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.*;
import static io.github.qizhi.clusterrendertest.State.Step;

/** Console on the main display. Every session is started and stopped explicitly. */
public class MainActivity extends Activity {
    static final Charset UTF8=Charset.forName("UTF-8");
    static final long MIB=1024L*1024L;
    static final int[] DURATIONS={15,30,60,120};
    static final String START="开始测试",STOP="停止测试",PACK="整理报告",USB="保存到 U 盘",
        DOWNLOAD="保存到 Download 文件夹",APP="备用：应用外部目录",PICKER="其他位置（系统选择器）";
    private static final String AUTO="自动选择（仅一个候选时）";
    private static final String README="Cluster Render Test R01 report. Public DisplayManager and Presentation API only."
        +" No network, CAN, display ownership or system changes.\n"
        +"Times are wall-clock ms and elapsed-realtime ms. timeline.txt lines: wall elapsed event key=value ...\n"
        +"A session that reached RENDERING had its window attached, drawn and accepted by the window manager."
        +" It does not prove what the physical cluster showed, window order, or coexistence with OEM warnings and CarPlay.\n"
        +"No personal data is collected. Review before sharing.\n";
    static final int ID_PARKED=1101,ID_DURATION=1102,ID_DISPLAY=1103;
    private static final String KEY_TARGET="target-id";
    private TextView status,progressText,device;
    private ScrollView scroll;
    private ProgressBar progressBar;
    private CheckBox parked;
    private Spinner duration,target;
    private Button startButton,stopButton,packButton;
    private Button downloadButton,usbButton,appButton,pickerButton;
    private final Handler ui=new Handler();
    private State shown;
    private static boolean initialized;
    // Main thread only: the usable displays behind the target spinner.
    private List<Displays.Info> choices=new ArrayList<>();
    private int unavailable=-1;
    private final DisplayManager.DisplayListener inventoryListener=new DisplayManager.DisplayListener(){
        public void onDisplayAdded(int id){refreshTargets();}
        public void onDisplayRemoved(int id){refreshTargets();}
        public void onDisplayChanged(int id){refreshTargets();}
    };
    AlertDialog pendingDialog;
    // Main thread only: confirmations shown so far. Tests check that none opens without the acknowledgement.
    volatile int confirmations;
    private enum Target { DOWNLOAD,USB,APP,PICKER }
    private static Target pending;

    static void progress(String phase,int percent){State.update(null,phase,percent);}
    static void verifying(){State.update(Step.VERIFYING,"校验报告目录与清单",-1);}
    static void syncProgress(String phase,int percent){State.update(Step.SYNCING,phase,percent);}
    static void checkExportProgress(String phase,int percent){State.update(Step.EXPORT_VERIFYING,phase,percent);}
    static int scaled(long done,long total,int from,int to){return total<=0?to:from+(int)Math.min(to-from,done*(to-from)/total);}
    static String amount(long n){return String.format(Locale.US,"%.1f MiB",n/(double)MIB);}

    private final Runnable refresh=new Runnable(){
        public void run(){render();ui.postDelayed(this,200);}
    };
    private void render(){
        State s=State.current;
        if(shown==s)return;
        if(shown==null||shown.step!=s.step){
            device.setText("Cluster Render Test R01    Android "+Build.VERSION.RELEASE+" / API "+Build.VERSION.SDK_INT
                +"    内部可用 "+amount(getFilesDir().getUsableSpace()));
            refreshTargets();
        }
        if(shown!=null&&shown.step!=s.step&&!s.busy())scroll.scrollTo(0,0);
        shown=s;
        progressText.setText(s.message+(s.percent<0?"":"   "+s.percent+"%"));
        progressBar.setVisibility(s.busy()||s.percent>=0?View.VISIBLE:View.GONE);
        progressBar.setIndeterminate(s.percent<0);
        if(s.percent>=0)progressBar.setProgress(s.percent);
        startButton.setEnabled(!s.busy()&&!ClusterRenderService.sessionOpen());
        stopButton.setEnabled(s.active());
        parked.setEnabled(!s.busy());duration.setEnabled(!s.busy());target.setEnabled(!s.busy());
        for(Button b:new Button[]{usbButton,downloadButton,pickerButton,appButton})b.setEnabled(s.canSave());
        packButton.setEnabled(!s.busy()&&s.directory!=null&&!ClusterRenderService.sessionOpen());
        status.setText((s.step==Step.ERROR?s.message+"\n":"")+s.summary+(s.destination.isEmpty()?"":"\n"+s.destination));
        status.setVisibility(status.length()==0?View.GONE:View.VISIBLE);
    }
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);page.setPadding(12,4,12,4);page.setBackgroundColor(Color.BLACK);setContentView(page);
        device=label(page,"",15);
        progressText=label(page,"",17);progressText.setMaxLines(2);
        progressBar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);page.addView(progressBar,new LinearLayout.LayoutParams(-1,-2));
        scroll=new ScrollView(this);
        page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);scroll.addView(body);
        status=label(body,"",15);status.setTextIsSelectable(true);
        LinearLayout row=row(body);
        startButton=button(row,START,v->requestStart());
        stopButton=button(row,STOP,v->requestStop());
        row=row(body);
        duration=new Spinner(this);duration.setId(ID_DURATION);
        ArrayAdapter<String> lengths=new ArrayAdapter<>(this,android.R.layout.simple_spinner_item,
            new String[]{"15 秒","30 秒","60 秒（默认）","120 秒"});
        lengths.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        duration.setAdapter(lengths);duration.setSelection(2);
        row.addView(duration,new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1));
        target=new Spinner(this);target.setId(ID_DISPLAY);
        // Spinner normally restores a row number. That row can now belong to another display.
        target.setSaveEnabled(false);
        row.addView(target,new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,2));
        parked=new CheckBox(this);parked.setId(ID_PARKED);parked.setText("车辆已停放（驻车或拉手刹），仅在停车状态测试");body.addView(parked);
        row=row(body);
        packButton=button(row,PACK,v->rebuild());
        row=row(body);
        usbButton=button(row,USB,v->export(Target.USB));
        downloadButton=button(row,DOWNLOAD,v->export(Target.DOWNLOAD));
        row=row(body);
        appButton=button(row,APP,v->export(Target.APP));
        pickerButton=button(row,PICKER,v->export(Target.PICKER));
        if(Build.VERSION.SDK_INT<19)pickerButton.setVisibility(View.GONE);
        label(body,"点“开始测试”后，测试图案显示到外部显示器，到时或点“停止测试”即清除；显示器被移除或窗口被隐藏时也会停止，"
            +"不会自动重新获取。只用公开的 DisplayManager/Presentation，不申请仪表显示权，不发送 CAN，不修改车机设置。"
            +"本工具只证明窗口已附着并绘制，不能证明仪表实际显示的内容、层级，或与原厂警示、CarPlay 共存。行驶中不要操作。\n"
            +"多次测试追加到同一份报告，点“整理报告”后可保存。日志只含系统版本和显示器信息，不含个人数据。",14);
        if(!initialized){initialized=true;restoreLatest();}
        shown=null;render();
        if(b!=null)refreshTargets(b.getInt(KEY_TARGET,-1));
    }
    private TextView label(LinearLayout parent,String text,int size){
        TextView t=new TextView(this);t.setTextSize(size);t.setText(text);parent.addView(t);return t;
    }
    private LinearLayout row(LinearLayout parent){LinearLayout l=new LinearLayout(this);parent.addView(l);return l;}
    private Button button(LinearLayout l,String name,View.OnClickListener cb){
        Button b=new Button(this);b.setTextSize(15);b.setText(name);b.setOnClickListener(cb);
        l.addView(b,new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1));return b;
    }
    /** Main thread. Rebuilds the target list and keeps the chosen display while it stays usable. */
    private void refreshTargets(){refreshTargets(selectedDisplay());}
    private void refreshTargets(int keep){
        DisplayManager manager=(DisplayManager)getSystemService(DISPLAY_SERVICE);
        List<Displays.Info> fresh=Displays.candidates(Displays.inventory(manager));
        List<String> items=new ArrayList<>();
        items.add(AUTO);
        int position=0;
        for(Displays.Info info:fresh){
            if(info.id==keep)position=items.size();
            items.add("id="+info.id+"  "+info.name+"  "+info.width+"x"+info.height);
        }
        unavailable=-1;
        if(keep>=0&&position==0){
            unavailable=keep;position=items.size();
            items.add("id="+keep+" 已断开，请重新选择");
        }
        choices=fresh;
        boolean same=target.getCount()==items.size();
        for(int i=0;same&&i<items.size();i++)same=items.get(i).equals(target.getItemAtPosition(i));
        if(same){if(position!=target.getSelectedItemPosition())target.setSelection(position);return;}
        ArrayAdapter<String> adapter=new ArrayAdapter<>(this,android.R.layout.simple_spinner_item,items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        target.setAdapter(adapter);
        target.setSelection(position);
    }
    int selectedDisplay(){
        int position=target.getSelectedItemPosition();
        return position<=0?-1:position>choices.size()?unavailable:choices.get(position-1).id;
    }
    @Override protected void onSaveInstanceState(Bundle out){
        out.putInt(KEY_TARGET,selectedDisplay());super.onSaveInstanceState(out);
    }
    @Override protected void onStart(){
        super.onStart();ClusterRenderService.ownerStarted(this);
        ((DisplayManager)getSystemService(DISPLAY_SERVICE)).registerDisplayListener(inventoryListener,ui);
        refreshTargets();
    }
    @Override protected void onStop(){
        ((DisplayManager)getSystemService(DISPLAY_SERVICE)).unregisterDisplayListener(inventoryListener);
        if(pendingDialog!=null)pendingDialog.dismiss();
        ClusterRenderService.ownerStopped(this);super.onStop();
    }
    @Override protected void onResume(){super.onResume();Timeline.log("activity_resume");ui.post(refresh);}
    @Override protected void onPause(){Timeline.log("activity_pause");ui.removeCallbacks(refresh);super.onPause();}
    @Override protected void onDestroy(){if(pendingDialog!=null)pendingDialog.dismiss();super.onDestroy();}

    /** The parked acknowledgement is required before the Start button opens its confirmation. */
    void requestStart(){
        if(State.current.busy()||ClusterRenderService.sessionOpen())return;
        if(pendingDialog!=null&&pendingDialog.isShowing())return;
        if(!parked.isChecked()){Toast.makeText(this,"请先确认车辆已停放",Toast.LENGTH_SHORT).show();return;}
        final int seconds=DURATIONS[Math.max(0,Math.min(DURATIONS.length-1,duration.getSelectedItemPosition()))];
        refreshTargets();
        final int id=selectedDisplay(), expected=expectedTarget(id);
        if(id>=0&&id==unavailable){
            Toast.makeText(this,"所选显示器已断开，请先重新选择",Toast.LENGTH_LONG).show();return;
        }
        String label=expected<0?"当前没有唯一可用目标，将记录拒绝原因。":"本次目标为显示器 id="+expected+"。";
        pendingDialog=new AlertDialog.Builder(this).setTitle("请确认车辆已停放")
            .setMessage(label+"测试将在 "+seconds+" 秒后自动停止，可随时点“停止测试”。不接管仪表显示权。"
                +"若原厂警示或控件被遮挡，或出现显示异常，请立即停止。")
            .setNegativeButton("取消",null)
            .setPositiveButton("开始",(d,w)->{
                if(id!=selectedDisplay()||expected!=expectedTarget(id)||(id>=0&&!present(id))){
                    Toast.makeText(this,"显示器已变化，请重新确认目标",Toast.LENGTH_LONG).show();
                    return;
                }
                startTest(seconds,id,expected);
            }).show();
        confirmations++;
    }
    /** Usable displays right now, asked directly instead of through the spinner. */
    int[] candidateIds(){
        List<Displays.Info> usable=Displays.candidates(Displays.inventory((DisplayManager)getSystemService(DISPLAY_SERVICE)));
        int[] ids=new int[usable.size()];
        for(int i=0;i<ids.length;i++)ids[i]=usable.get(i).id;
        return ids;
    }
    int candidateCount(){return candidateIds().length;}
    private int expectedTarget(int selected){
        if(selected>=0)return selected;
        int[] ids=candidateIds();
        return ids.length==1?ids[0]:-1;
    }
    private boolean present(int id){
        for(int candidate:candidateIds())if(candidate==id)return true;
        return false;
    }
    void setParked(boolean value){parked.setChecked(value);}
    void selectDuration(int seconds){
        for(int i=0;i<DURATIONS.length;i++)if(DURATIONS[i]==seconds)duration.setSelection(i);
    }
    /** Explicit Start. The service repeats every check before it opens a session. */
    boolean startTest(int seconds,int displayId){
        return startTest(seconds,displayId,expectedTarget(displayId));
    }
    private boolean startTest(int seconds,int displayId,int expected){
        if(State.current.busy()||ClusterRenderService.sessionOpen()||!parked.isChecked()
                ||ClusterRenderService.owner!=this||isFinishing())return false;
        long request=State.reserveStart();
        if(request==0)return false;
        Intent i=new Intent(this,ClusterRenderService.class).setAction(ClusterRenderService.ACTION_START)
            .putExtra("request",request).putExtra("expected",expected)
            .putExtra("duration",seconds).putExtra("display",displayId).putExtra("ack",true);
        try{
            if(Build.VERSION.SDK_INT>=26)Modern26.start(this,i);
            else if(startService(i)==null)throw new IllegalStateException("服务不可用");
        }catch(Exception e){
            State.cancelStart(request);State.failed("无法启动服务："+e.getClass().getSimpleName(),true);
            render();return false;
        }
        render();
        return true;
    }
    void requestStop(){
        if(!State.stop()){render();return;}
        render();
        // The service also ends the session by itself when this request does not arrive.
        try{startService(new Intent(this,ClusterRenderService.class).setAction(ClusterRenderService.ACTION_STOP)
            .putExtra("request",State.requestId()));}
        catch(Exception e){State.update(null,"停止请求失败，稍后自动停止："+e,-1);}
    }

    /** Report directory for the next session: the latest one while it is still unpacked. */
    static File openReport(Context context)throws IOException{
        File parent=context.getFilesDir();
        File dir=latestReport(parent);
        if(dir==null||report(dir).isFile()||pendingPack(dir).exists()){
            File fresh=null;
            for(int attempt=0;attempt<50&&fresh==null;attempt++){
                File candidate=new File(parent,"report-"+System.currentTimeMillis());
                if(candidate.mkdir())fresh=candidate;else SystemClock.sleep(2);
            }
            if(fresh==null)throw new IOException("无法创建新报告目录");
            dir=fresh;
            writeFile(new File(dir,"README.txt"),README);
            writeHardware(dir);
            File pointer=new File(parent,"latest-report.pending");
            commitText(pointer,dir.getName()+"\n");
            if(!pointer.renameTo(new File(parent,"latest-report.txt")))throw new IOException("无法登记新报告");
        }
        Timeline.open(dir);
        Timeline.log("report_open","name",dir.getName());
        return dir;
    }
    static void writeHardware(File dir)throws IOException{
        writeFile(new File(dir,"hardware.txt"),"version=R01\nSDK="+Build.VERSION.SDK_INT+"\nrelease="+Build.VERSION.RELEASE
            +"\nmanufacturer="+Build.MANUFACTURER+"\nmodel="+Build.MODEL
            +"\nABIs="+(Build.VERSION.SDK_INT>=21?Modern21.abis():Build.CPU_ABI+","+Build.CPU_ABI2)
            +"\nboard="+Build.BOARD+"\nhardware="+Build.HARDWARE+"\n");
    }
    /** One block per session, so removed and re-added displays stay visible in the history. */
    static void writeInventory(File report,int index,List<Displays.Info> all)throws IOException{
        StringBuilder block=new StringBuilder("session="+index+" wall="+System.currentTimeMillis()+"\n");
        for(Displays.Info info:all)block.append(info.line()).append('\n');
        try(FileOutputStream out=new FileOutputStream(new File(report,"display-inventory.txt"),true)){
            out.write(block.toString().getBytes(UTF8));
        }
    }
    static void writeSession(File report,int index,String outcome,String detail,long frames,String mode,int displayId,
                             long total,long rendered,int limit)throws IOException{
        if(report==null)return;
        File folder=new File(report,"sessions");
        if(!folder.isDirectory()&&!folder.mkdirs()&&!folder.isDirectory())throw new IOException("无法创建会话目录");
        writeFile(new File(folder,String.format(Locale.US,"%03d-%d.txt",index,System.currentTimeMillis())),
            "index="+index+"\noutcome="+outcome+"\ndetail="+detail+"\nmode="+mode+"\ndisplay="+displayId
            +"\nframes="+frames+"\nlimit_s="+limit+"\ntotal_ms="+total+"\nrender_ms="+rendered+"\n");
    }
    static String outcomeText(String outcome,int limit){
        switch(outcome){
            case "USER_STOP":return "已按请求停止";
            case "TIMEOUT":return "已到时自动停止（"+limit+" 秒）";
            case "DISPLAY_REMOVED":return "外部显示器已移除，测试已停止";
            case "WINDOW_HIDDEN":return "显示窗口被系统隐藏，测试已停止。标准 Presentation 依赖前台界面";
            case "DETACHED":case "ATTACH_TIMEOUT":case "FRAME_STALL":return "显示窗口未按预期持续绘制，测试已停止";
            case "SHOW_FAILED":return "系统拒绝了显示窗口";
            case "NO_PRESENTATION_DISPLAY":return "没有可用于 Presentation 的外部显示器（已排除主屏）";
            case "AMBIGUOUS_DISPLAY":return "有多个外部显示器，请在列表中明确选择一个";
            case "SELECTED_DISPLAY_UNAVAILABLE":return "所选显示器当前不可用";
            case "NO_OWNER_ACTIVITY":return "前台界面未就绪，无法显示";
            case "TASK_REMOVED":case "SERVICE_DESTROYED":return "后台服务被结束，测试已停止";
            case "RELEASE_FAILED":return "无法确认测试窗口已移除，请结束本工具，勿继续测试";
            default:return "测试未能开始或已异常停止";
        }
    }
    static String summaryText(String outcome,String detail,long frames,String mode,int displayId,long total,long rendered,int limit){
        return "结果 "+outcome+" · "+outcomeText(outcome,limit)
            +"\n窗口 "+(mode.isEmpty()?"未创建":("SERVICE".equals(mode)?"服务独立窗口":"前台界面窗口"))
            +" · 显示器 id="+displayId+" · 帧 "+frames
            +"\n总时长 "+total/1000+" 秒 · 渲染 "+rendered/1000+" 秒 · 上限 "+limit+" 秒"
            +(detail==null||detail.isEmpty()?"":"\n原因 "+detail);
    }

    private void restoreLatest(){
        File dir=latestReport(getFilesDir());
        if(dir==null)return;
        State.preparing(dir,true);
        if(!report(dir).isFile()||pendingPack(dir).exists()){
            State.failed("有未整理或中断的测试记录，原始数据已保留。请先点“整理报告”",false);return;
        }
        new Thread(()->{
            try{verifyZip(report(dir),true,0,99);State.ready(dir,summary(dir));}
            catch(Exception ex){State.failed("报告复核失败，请重新整理："+ex,false);}
        },"render-restore").start();
    }
    private static String summary(File dir)throws IOException{
        File zip=report(dir);
        String info="未找到摘要";
        try(BufferedReader r=new BufferedReader(new InputStreamReader(new FileInputStream(new File(dir,"report-summary.txt")),UTF8))){
            String line;while((line=r.readLine())!=null)if(line.startsWith("summary="))info=line.substring(8);
        }
        return zip.getName()+" · "+zip.length()+" 字节\n"+info;
    }
    void rebuild(){
        State s=State.current;
        if(s.busy()||ClusterRenderService.sessionOpen()||s.directory==null)return;
        File dir=s.directory;
        State.preparing(dir,false);render();
        Timeline.log("report_pack","name",dir.getName());
        // From here the timeline is an input of the pack and must not change.
        Timeline.close();
        new Thread(()->{
            try{pack(dir);State.ready(dir,summary(dir));}
            catch(Exception ex){State.failed("整理失败，原始数据保留："+ex,false);}
        },"render-pack").start();
    }
    private void export(Target target){
        if(!State.current.canSave())return;
        if(target==Target.PICKER||(target==Target.DOWNLOAD&&Build.VERSION.SDK_INT>=29)){
            if(!State.reserve(Step.PICKER,"等待选择位置。请新建文件，勿覆盖已有报告"))return;
            Intent i=new Intent("android.intent.action.CREATE_DOCUMENT").addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip").putExtra(Intent.EXTRA_TITLE,"ClusterRender-R01-"+System.currentTimeMillis()+".zip");
            try{startActivityForResult(i,10);}catch(Exception e){State.failed("系统选择器不可用，请换保存位置："+e,true);}
        }else if(Build.VERSION.SDK_INT>=23&&Build.VERSION.SDK_INT<=28&&target!=Target.APP&&!Modern23.hasStorage(this)){
            if(!State.reserve(Step.PERMISSION,"等待存储权限"))return;
            pending=target;
            try{Modern23.requestStorage(this);}catch(Exception e){State.failed("无法申请权限："+e,true);}
        }else if(State.reserve(Step.EXPORTING,"检查源报告"))performExport(target,null);
        render();
    }
    @android.annotation.TargetApi(23) @Override public void onRequestPermissionsResult(int r,String[] p,int[] grants){
        super.onRequestPermissionsResult(r,p,grants);
        if(r!=20||State.current.step!=Step.PERMISSION)return;
        if(grants.length>0&&grants[0]==PackageManager.PERMISSION_GRANTED&&pending!=null)performExport(pending,null);
        else State.failed("存储权限被拒绝，可以选择备用位置",true);
        pending=null;
    }
    @Override protected void onActivityResult(int req,int result,Intent data){
        super.onActivityResult(req,result,data);
        if(req!=10||State.current.step!=Step.PICKER)return;
        if(result!=RESULT_OK||data==null||data.getData()==null)State.failed("已取消选择，可重新保存",true);
        else performExport(Target.PICKER,data.getData());
    }
    private void performExport(Target target,android.net.Uri uri){
        State.update(Step.EXPORTING,"正在校验源报告",0);
        final Context context=getApplicationContext();
        File src=report(State.current.directory);
        new Thread(()->{
            boolean valid=false;
            try{
                verifyZip(src,true,0,10);
                String hash=Storage.hash(src,10,15,"计算源报告 SHA256");
                long length=src.length();
                valid=true;
                State.update(Step.EXPORTING,"检查目标位置",15);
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
                State.success(dest,length,hash);
            }catch(Exception ex){
                State.failed((valid?"保存失败，原始数据保留，可换位置重试：":"源报告异常，请重新整理：")+ex,valid);
                android.util.Log.e("ClusterRender","Export failed",ex);
            }
        },"render-export").start();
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
    static File latestReport(File parent){
        File pointer=new File(parent,"latest-report.txt");
        File pendingFile=new File(parent,"latest-report.pending");
        if(pendingFile.isFile())pointer=pendingFile;
        if(pointer.isFile()){
            try(BufferedReader r=new BufferedReader(new InputStreamReader(new FileInputStream(pointer),UTF8))){
                String name=r.readLine();
                if(name!=null&&name.matches("report-[0-9]+")){
                    File dir=new File(parent,name);if(dir.isDirectory())return dir;
                }
            }catch(IOException ignored){}
        }
        File[] dirs=parent.listFiles();File best=null;
        if(dirs!=null)for(File f:dirs)if(f.isDirectory()&&f.getName().matches("report-[0-9]+")
            &&(best==null||f.lastModified()>best.lastModified()))best=f;
        return best;
    }
    private static void commitText(File target,String contents)throws IOException{
        try(FileOutputStream stream=new FileOutputStream(target)){
            stream.write(contents.getBytes(UTF8));stream.flush();stream.getFD().sync();
        }
    }
    static File report(File dir){return new File(dir.getParentFile(),"ClusterRender-R01-"+dir.getName()+".zip");}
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
    static File pack(File dir)throws Exception{
        File marker=pendingPack(dir);
        commitText(marker,"pending\n");
        File result=ReportZip.pack(dir);
        if(!marker.delete())throw new IOException("无法完成报告状态记录");
        return result;
    }
    static void verifyZip(File f,boolean show,int from,int to)throws Exception{
        ReportZip.verifyZip(f,show,from,to);
    }
    static void syncDirectory(File dir)throws Exception{Storage.syncDirectory(dir);}
    @android.annotation.TargetApi(21) static class Modern21 {static String abis(){return Arrays.toString(Build.SUPPORTED_ABIS);}}
    @android.annotation.TargetApi(23) static class Modern23 {
        static boolean hasStorage(Activity a){return a.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED;}
        static void requestStorage(Activity a){a.requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},20);}
    }
    @android.annotation.TargetApi(26) static class Modern26 {
        static void start(Context c,Intent i){c.startForegroundService(i);}
        static Notification.Builder notification(Service s){NotificationManager nm=(NotificationManager)s.getSystemService(NOTIFICATION_SERVICE);nm.createNotificationChannel(new NotificationChannel("render","Cluster Render Test",NotificationManager.IMPORTANCE_LOW));return new Notification.Builder(s,"render");}
    }
}
