package org.newslazer.mobile;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.*;

import android.text.*;
import android.text.format.Formatter;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private static final int PICK_FILE=11, PICK_DOWNLOADS=12;
    private String releaseTitle="";
    private enum Accent {
        BLUE("Blue",R.color.accent_blue,R.color.brand_blue,R.style.AccentBlue),
        TEAL("Teal",R.color.accent_teal,R.color.brand_teal,R.style.AccentTeal),
        GREEN("Green",R.color.accent_green,R.color.brand_green,R.style.AccentGreen),
        ORANGE("Orange",R.color.accent_orange,R.color.brand_orange,R.style.AccentOrange),
        ROSE("Rose",R.color.accent_rose,R.color.brand_rose,R.style.AccentRose),
        PURPLE("Purple",R.color.accent_purple,R.color.brand_purple,R.style.AccentPurple);

        final String label;
        final int color, brand, style;
        Accent(String label,int color,int brand,int style){
            this.label=label; this.color=color; this.brand=brand; this.style=style;
        }
    }
    private Accent palette;
    private int brand;
    private int ink, accent, muted, selection, surface;
    private LinearLayout shell, navigation, banner, bar;
    private Button settingsButton;
    private int destination;
    private int navigationWidth=-1;
    private LinearLayout root, content;
    private TextView status;
    private ProgressBar spinner;
    private Button cancel;
    private SharedPreferences prefs;
    private String host, user="", password="", query="", group;
    private boolean rememberedLogin, savedLoginUnavailable;
    private int port, page;
    private Indexer indexer;
    private String apiUrl="", searchText="", groupNames="";
    private List<Indexer.Result> results;
    private List<Nzb.Entry> localResults;
    private TextView transferStatus;
    private Button stopTransfer;
    private enum Source { CATALOG, RECENT, NEWZNAB }
    private Source source=Source.RECENT;
    private List<CatalogXml.Result> catalogResults;
    private String catalogPin="", catalogText="";
    private int catalogPage;
    private HeaderSearch.Index recentIndex;
    private List<String> indexedGroups=Collections.emptyList();
    private List<String> matches;
    private List<Nntp.Article> articles;
    private List<Nzb.Entry> entries;
    private final Set<Nzb.Entry> saved=new HashSet<>();
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final BrowseSession browse=new BrowseSession();
    private NetworkJob networkJob;
    private Future<?> job;
    private volatile int generation;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs=getSharedPreferences("reader", MODE_PRIVATE);
        host=prefs.getString("host","news.eweka.nl");
        source=Catalog.supports(host)?Source.CATALOG:Source.RECENT;
        port=prefs.getInt("port",563);
        ink=getColor(R.color.ink);
        muted=getColor(R.color.muted);
        surface=getColor(R.color.panel);
        String savedAccent=prefs.getString("accent","");
        Accent initial=Accent.BLUE;
        for(Accent choice:Accent.values())if(choice.name().equals(savedAccent))initial=choice;
        setAccent(initial);
        shell=column();
        root=column();
        banner=row();
        banner.setPadding(dp(20),dp(10),dp(20),dp(4));
        ImageView mark=new ImageView(this);
        mark.setImageResource(R.drawable.logo);
        bindAccent(mark,()->mark.setBackground(shape(brand,9)));
        banner.addView(mark,dp(34),dp(34));
        TextView title=label("NewsLazer",22,ink);
        title.setPaddingRelative(dp(10),0,0,0);
        banner.addView(title,weight());
        settingsButton=button("Settings",v->settings());
        root.addView(banner);
        bar=row();
        spinner=new ProgressBar(this);
        bindAccent(spinner,()->spinner.setIndeterminateTintList(ColorStateList.valueOf(accent)));
        bar.addView(spinner,dp(22),dp(22));
        status=label("",13,muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPadding(dp(12),dp(6),dp(8),dp(6));
        bar.addView(status,weight());
        cancel=button("Cancel",v->stopJob());
        bar.addView(cancel);
        bar.setPadding(dp(8),0,dp(8),0);
        root.addView(bar);
        LinearLayout transfers=row();
        transferStatus=accentLabel("",14);
        transferStatus.setPadding(dp(16),dp(6),dp(8),dp(6));
        transferStatus.setMaxLines(4);
        transfers.addView(transferStatus,weight());
        transferStatus.setOnClickListener(v->{if(job==null)downloads();});
        stopTransfer=button("Stop",v->TransferService.cancel());
        stopTransfer.setOnClickListener(v->TransferService.cancel());
        transfers.addView(stopTransfer);
        root.addView(transfers);
        content=column();
        content.setPadding(dp(16),0,dp(16),0);
        root.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        navigation=row();
        navigation.setBackgroundColor(surface);
        arrange(getResources().getConfiguration());
        // With adjustResize, the decor may consume IME insets before they reach the content.
        Rect visible=new Rect();
        shell.getViewTreeObserver().addOnGlobalLayoutListener(()->{
            shell.getWindowVisibleDisplayFrame(visible);
            boolean typing=shell.getRootView().getHeight()-visible.bottom>dp(120);
            navigation.setVisibility(typing?View.GONE:View.VISIBLE);
            boolean compact=getResources().getConfiguration().screenHeightDp<480;
            banner.setVisibility(typing || compact?View.GONE:View.VISIBLE);
        });
        if(Build.VERSION.SDK_INT>=35){
            shell.setOnApplyWindowInsetsListener((view,insets)->{
                Insets safe=insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(safe.left,safe.top,safe.right,safe.bottom);
                return insets;
            });
        }
        setContentView(shell);
        idle();
        boolean showDownloads="SHOW_DOWNLOADS".equals(getIntent().getAction());
        if(showDownloads)downloads(); else account();
        TransferService.restore(getApplicationContext());
        restoreLogin();
    }

    @Override public void onConfigurationChanged(Configuration config){
        super.onConfigurationChanged(config);
        arrange(config);
        selectDestination(destination);
    }

    private void arrange(Configuration config){
        boolean rail=config.screenWidthDp>=600;
        shell.removeAllViews();
        shell.setOrientation(rail?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);
        navigation.setOrientation(rail
                ?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        navigation.setGravity(Gravity.CENTER);
        navigation.setPadding(0,dp(6),0,dp(6));
        if(rail){
            shell.addView(navigation,dp(100),-1);
            shell.addView(root,new LinearLayout.LayoutParams(0,-1,1));
        }else{
            shell.addView(root,new LinearLayout.LayoutParams(-1,0,1));
            shell.addView(navigation,-1,-2);
        }
        int gutter=dp(Math.max(0,(config.screenWidthDp-(rail?100:0)-720)/2));
        root.setPadding(gutter,0,gutter,0);
        boolean compact=config.screenHeightDp<480;
        banner.setVisibility(compact?View.GONE:View.VISIBLE);
        LinearLayout parent=compact?bar:banner;
        if(settingsButton.getParent()!=parent){
            if(settingsButton.getParent()!=null)((ViewGroup)settingsButton.getParent()).removeView(settingsButton);
            parent.addView(settingsButton);
        }
    }

    private void restoreLogin(){
        runTask("Restoring sign-in…",false,token->{
            try{
                SavedLogin.Entry savedAccount=SavedLogin.read(this);
                return ()->{
                    if(savedAccount!=null){
                        host=savedAccount.host; port=savedAccount.port;
                        user=savedAccount.user; password=savedAccount.password;
                        catalogPin=savedAccount.catalogPin;
                        rememberedLogin=true;
                        source=Catalog.supports(host)?Source.CATALOG:Source.RECENT;
                    }
                    if("SHOW_DOWNLOADS".equals(getIntent().getAction()))downloads(); else account();
                };
            }catch(IOException unavailable){
                return ()->{
                    savedLoginUnavailable=true;
                    account();
                    status.setText("Saved sign-in could not be opened. You can connect again or clear it.");
                };
            }
        });
    }

    private static int mix(int from,int to,float amount){
        return Color.rgb(
                Math.round(Color.red(from)*(1-amount)+Color.red(to)*amount),
                Math.round(Color.green(from)*(1-amount)+Color.green(to)*amount),
                Math.round(Color.blue(from)*(1-amount)+Color.blue(to)*amount));
    }
    private void setAccent(Accent choice){
        palette=choice;
        getTheme().applyStyle(choice.style,true);
        accent=getColor(choice.color);
        boolean dark=getResources().getConfiguration().isNightModeActive();
        selection=mix(surface,accent,dark?0.20f:0.11f);
        brand=getColor(choice.brand);
    }

    // Keep callbacks on the views they style so removed screens aren't retained.
    private void bindAccent(View view,Runnable apply){
        view.setTag(R.id.apply_accent,apply);
        apply.run();
    }
    private void refreshAccent(View view){
        Runnable apply=(Runnable)view.getTag(R.id.apply_accent);
        if(apply!=null)apply.run();
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)refreshAccent(group.getChildAt(i));
        }
    }
    private void settings(){
        Dialog dialog=new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView scroll=new ScrollView(this);
        LinearLayout panel=column();
        panel.setMinimumWidth(dp(336));
        panel.setPadding(dp(20),dp(14),dp(20),dp(18));
        panel.addView(label("Settings",24,ink));
        panel.addView(label("Accent colour",15,muted));
        RadioGroup choices=new RadioGroup(this);
        for(Accent choice:Accent.values()){
            RadioButton option=new RadioButton(this);
            option.setText(choice.label);
            option.setTextSize(16);
            option.setTextColor(ink);
            option.setMinHeight(dp(54));
            option.setCompoundDrawablePadding(dp(16));
            option.setPaddingRelative(dp(12),0,dp(14),0);
            GradientDrawable swatch=shape(getColor(choice.color),14);
            swatch.setSize(dp(26),dp(26));
            option.setCompoundDrawablesRelativeWithIntrinsicBounds(null,null,swatch,null);
            option.setBackground(ripple(choice==palette?selection:Color.TRANSPARENT,16));
            choices.addView(option,-1,-2);
            option.setChecked(choice==palette);
            option.setOnClickListener(v->{
                dialog.dismiss();
                if(choice==palette)return;
                prefs.edit().putString("accent",choice.name()).apply();
                setAccent(choice);
                // Recolour in place to preserve drafts, scroll position and session-only logins.
                refreshAccent(root);
                navigation.removeAllViews();
                selectDestination(destination);
            });
        }
        panel.addView(choices);
        scroll.addView(panel);
        dialog.setContentView(scroll);
        Window window=dialog.getWindow();
        if(window!=null)window.setBackgroundDrawable(shape(surface,28));
        dialog.show();
    }

    private int dp(int px){return Math.round(px*getResources().getDisplayMetrics().density);}
    private LinearLayout.LayoutParams weight(){return new LinearLayout.LayoutParams(0,-2,1);}
    private LinearLayout column(){
        LinearLayout l=new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }
    private LinearLayout row(){
        LinearLayout l=new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }
    private TextView label(String text,int size,int color){
        TextView t=new TextView(this);
        t.setText(text); t.setTextSize(size); t.setTextColor(color);
        t.setPadding(0,dp(6),0,dp(6));
        t.setLineSpacing(0,1.08f);
        if(size>=20){
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setLetterSpacing(-0.025f);
            t.setAccessibilityHeading(true);
        }
        return t;
    }
    private TextView accentLabel(String text,int size){
        TextView t=label(text,size,accent);
        bindAccent(t,()->t.setTextColor(accent));
        return t;
    }
    private GradientDrawable shape(int color,int radius){
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        return bg;
    }
    private RippleDrawable ripple(int color,int radius){
        return new RippleDrawable(ColorStateList.valueOf((accent & 0xffffff)|0x30000000),
                shape(color,radius),shape(Color.WHITE,radius));
    }
    private Button button(String text,View.OnClickListener action){
        Button b=new Button(this);
        b.setAllCaps(false); b.setText(text); b.setTextSize(15);
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        b.setMinHeight(dp(48));
        b.setPadding(dp(8),dp(6),dp(8),dp(6));
        bindAccent(b,()->{
            b.setTextColor(accent);
            b.setBackground(ripple(Color.TRANSPARENT,28));
        });
        b.setOnClickListener(v->{if(job==null || v==cancel) action.onClick(v);});
        return b;
    }
    private Button primary(String text, View.OnClickListener action){
        Button b=button(text,action);
        b.setPadding(dp(20),dp(10),dp(20),dp(10));
        bindAccent(b,()->b.setBackground(ripple(accent,32)));
        b.setTextColor(getColor(R.color.on_accent));
        return b;
    }
    private EditText field(String hint,String value,int type){
        EditText e=new EditText(this);
        e.setSingleLine(true); e.setInputType(type); e.setHint(hint);
        e.setText(value); e.setTextSize(16); e.setSaveEnabled(false);
        e.setTypeface(Typeface.DEFAULT);
        e.setMinHeight(dp(52));
        e.setTextColor(ink);
        e.setHintTextColor(muted);
        e.setPadding(dp(14),dp(10),dp(14),dp(10));
        bindAccent(e,()->styleField(e));
        return e;
    }
    private void styleField(EditText e){
        e.setHighlightColor((accent & 0xffffff)|0x50000000);
        Drawable cursor=e.getTextCursorDrawable();
        if(cursor!=null){
            cursor.mutate().setTint(accent);
            e.setTextCursorDrawable(cursor);
        }
        StateListDrawable states=new StateListDrawable();
        GradientDrawable focused=shape(surface,16);
        focused.setStroke(dp(2),accent);
        states.addState(new int[]{android.R.attr.state_focused},focused);
        states.addState(new int[0],shape(getColor(R.color.field),16));
        e.setBackground(states);
    }
    private void screen(int index,String message){
        if(index!=4){
            renderSavedFiles=null;
            noSavedFiles=null;
        }
        page=index>=3?index+2:index; updateBackHandler();
        transferStatus.setVisibility(index!=4 && TransferService.active()?View.VISIBLE:View.GONE);
        stopTransfer.setVisibility(index!=4 && TransferService.active()?View.VISIBLE:View.GONE);
        content.removeAllViews();
        status.setText(message);
        selectDestination(index);
    }
    private void selectDestination(int index){
        int width=getResources().getConfiguration().screenWidthDp;
        if(destination==index && navigationWidth==width && navigation.getChildCount()>0)return;
        destination=index;
        navigationWidth=width;
        navigation.removeAllViews();
        boolean rail=navigation.getOrientation()==LinearLayout.VERTICAL;
        String[] names={"Account","Groups","Files","Search","Downloads"};
        int[] icons={R.drawable.nav_account,R.drawable.nav_groups,R.drawable.nav_files,R.drawable.nav_search,R.drawable.nav_downloads};
        for(int i=0;i<names.length;i++){
            int n=i;
            boolean selected=i==index;
            LinearLayout tab=column();
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(0,dp(4),0,dp(4));
            tab.setBackground(ripple(Color.TRANSPARENT,24));
            tab.setSelected(selected);
            tab.setFocusable(true);
            tab.setContentDescription(names[i]);
            ImageView icon=new ImageView(this);
            icon.setImageResource(icons[i]);
            icon.setColorFilter(selected?accent:muted);
            icon.setScaleType(ImageView.ScaleType.CENTER);
            if(selected)icon.setBackground(shape(selection,20));
            tab.addView(icon,dp(Math.max(0,Math.min(62,width/5-4))),dp(32));
            TextView name=label(names[i],12,selected?ink:muted);
            name.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            name.setPadding(0,dp(3),0,0);
            name.setSingleLine();
            name.setAutoSizeTextTypeUniformWithConfiguration(9,12,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            name.setGravity(Gravity.CENTER);
            tab.addView(name);
            tab.setOnClickListener(v->{
                if(job!=null)return;
                getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(),0);
                if(n==0)account(); else if(n==1)groups(); else if(n==2)files(); else if(n==3)search(); else downloads();
            });
            if(rail)navigation.addView(tab,-1,-2); else navigation.addView(tab,weight());
        }
    }
    private void spaced(LinearLayout parent,View child,int gap){
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);
        params.topMargin=dp(gap);
        parent.addView(child,params);
    }
    private void beside(LinearLayout parent,View child,int width){
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(width,-2);
        params.setMarginStart(dp(8));
        parent.addView(child,params);
    }
    private LinearLayout card(){
        LinearLayout panel=column();
        panel.setBackground(shape(surface,24));
        panel.setPadding(dp(18),dp(16),dp(18),dp(18));
        return panel;
    }
    private void account(){
        screen(0,rememberedLogin?"Signed in  /  Saved on this phone":
                user.isEmpty()?"Sign in with your Usenet provider":"Signed in  /  Session only");
        ScrollView scroll=new ScrollView(this);
        LinearLayout stack=column();
        stack.setPadding(0,dp(8),0,dp(20));
        scroll.addView(stack);
        content.addView(scroll);
        LinearLayout hero=column();
        bindAccent(hero,()->{
            GradientDrawable gradient=new GradientDrawable(GradientDrawable.Orientation.BL_TR,
                    new int[]{mix(brand,Color.BLACK,0.38f),brand});
            gradient.setCornerRadius(dp(24));
            hero.setBackground(gradient);
        });
        hero.setPadding(dp(20),dp(16),dp(20),dp(16));
        hero.addView(label("Usenet account",28,Color.WHITE));
        hero.addView(label("NewsLazer uses TLS to protect your login.",14,Color.WHITE));
        stack.addView(hero);
        LinearLayout form=card();
        spaced(stack,form,12);
        EditText server=field("Server",host,InputType.TYPE_TEXT_VARIATION_URI|1);
        EditText number=field("Port",""+port,InputType.TYPE_CLASS_NUMBER);
        EditText name=field("Enter your username",user,InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|1);
        EditText secret=field("Enter your password","",InputType.TYPE_TEXT_VARIATION_PASSWORD|1);
        LinearLayout address=row();
        address.addView(server,weight()); beside(address,number,dp(82));
        LinearLayout captions=row();
        captions.addView(label("Server",14,ink),weight());
        beside(captions,label("TLS port",14,ink),dp(82));
        form.addView(captions);
        form.addView(address);
        spaced(form,label("Username",14,ink),8);
        form.addView(name);
        spaced(form,label("Password",14,ink),8);
        form.addView(secret);
        if(!user.isEmpty())secret.setHint("Leave blank to reuse password");
        CheckBox remember=new CheckBox(this);
        remember.setText("Remember sign-in on this phone");
        remember.setChecked(rememberedLogin);
        remember.setTextColor(ink);
        bindAccent(remember,()->remember.setButtonTintList(new ColorStateList(
                new int[][]{{android.R.attr.state_checked},{}},new int[]{accent,muted})));
        remember.setMinHeight(dp(48));
        spaced(form,remember,6);
        form.addView(new Space(this),-1,dp(6));
        form.addView(primary(user.isEmpty()?"Connect":"Reconnect",v->{
            String h=server.getText().toString().trim();
            int p;
            try {p=Integer.parseInt(number.getText().toString());}
            catch(NumberFormatException e){number.setError("Enter a port");return;}
            String u=name.getText().toString().trim(), entered=secret.getText().toString();
            String pw=entered.isEmpty() && sameAccount(h,p,u)
                    ? password : entered;
            if(h.isEmpty() || p<1 || p>65535){status.setText("Check the server and port.");return;}
            if(u.isEmpty() || pw.isEmpty()){status.setText("Enter your username and password.");return;}
            boolean persist=remember.isChecked();
            if(TransferService.active()){status.setText("Stop the transfer before reconnecting.");return;}
            runTask("Connecting…",token->{
                try(Nntp ignored=new Nntp(h,p,u,pw)){
                    return ()->completeLogin(h,p,u,pw,persist);
                }
            });
        }));
        if(!user.isEmpty()) form.addView(button("Sign out of "+host,v->{
            if(TransferService.active()){status.setText("Stop the transfer before signing out.");return;}
            clearLogin();
        }));
        else if(savedLoginUnavailable)form.addView(button("Clear saved sign-in",v->clearLogin()));
    }
    private boolean sameAccount(String server,int tlsPort,String username){
        return host.equalsIgnoreCase(server) && port==tlsPort && user.equals(username);
    }
    private void completeLogin(String newHost,int newPort,String newUser,String newPassword,boolean persist){
        String pin=sameAccount(newHost,newPort,newUser) ? catalogPin : "";
        runTask(persist?"Saving sign-in…":"Finishing sign-in…",false,token->{
            if(persist)SavedLogin.write(this,newHost,newPort,newUser,newPassword,pin);
            else if(rememberedLogin || savedLoginUnavailable)SavedLogin.clear(this);
            return ()->{
                resetAccountViews();
                host=newHost; port=newPort; user=newUser; password=newPassword;
                catalogPin=pin;
                rememberedLogin=persist; savedLoginUnavailable=false;
                prefs.edit().putString("host",host).putInt("port",port).apply();
                source=Catalog.supports(host)?Source.CATALOG:Source.RECENT;
                groups();
            };
        });
    }
    private void clearLogin(){
        runTask("Signing out…",false,token->{
            if(rememberedLogin || savedLoginUnavailable)SavedLogin.clear(this);
            return ()->{
                resetAccountViews();
                user=password="";
                rememberedLogin=savedLoginUnavailable=false;
                source=Catalog.supports(host)?Source.CATALOG:Source.RECENT;
                account();
            };
        });
    }
    private void resetAccountViews(){
        browse.reset();
        TransferService.forgetCompleted();
        handledCompletion=Collections.emptySet();
        catalogResults=null; catalogText=catalogPin=""; recentIndex=null;
        indexedGroups=Collections.emptyList(); indexer=null; results=null; localResults=null;
        apiUrl=groupNames=searchText=query=""; matches=null; articles=null; entries=null; releaseTitle="";
        saved.clear();
    }
    private boolean connected(){
        if(!user.isEmpty()) return true;
        account(); status.setText("Connect to your Usenet server first."); return false;
    }
    private Set<String> bookmarks(){
        return new TreeSet<>(prefs.getStringSet("stars."+host,Collections.emptySet()));
    }
    private void groups(){
        screen(1,user.isEmpty()?"Sign in to browse":host+"  /  TLS");
        LinearLayout search=row();
        EditText term=field("Find a group",query,InputType.TYPE_CLASS_TEXT
                |InputType.TYPE_TEXT_VARIATION_URI|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.addView(term,weight());
        Button find=primary("Search",v->{
            if(!connected())return;
            String value=term.getText().toString().trim();
            online("Finding groups…",client->{
                List<String> result=client.groups(value);
                return ()->{matches=result; query=value; groups();};
            });
        });
        beside(search,find,-2); content.addView(search);
        term.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        term.setOnEditorActionListener((v,id,event)->find.performClick());
        LinearLayout line=row();
        line.addView(label(matches==null?"Saved groups":"Matches · "+matches.size()+(matches.size()==250?"+":""),20,ink),weight());
        if(matches!=null) line.addView(button("Saved",v->{matches=null;query="";groups();}));
        content.addView(line);
        List<String> items=matches==null?new ArrayList<>(bookmarks()):matches;
        if(items.isEmpty())content.addView(label(matches==null?"Search by name, then open a group to save it.":"No groups found.",16,muted));
        list(items,new Rows<String>(){
            public String title(String s){return s;}
            public String detail(String s){return "";}
            public void open(String s){
                if(!connected())return;
                online("Loading articles…",client->{
                    List<Nntp.Article> data=client.articles(s,200);
                    return ()->{group=s;articles=data;overview();};
                });
            }
        });
    }
    private void overview(){
        screen(1,group);
        LinearLayout controls=row();
        controls.addView(button("‹ Groups",v->groups()),weight());
        Set<String> stars=bookmarks();
        controls.addView(button(stars.contains(group)?"Unsave":"Save group",v->{
            if(!stars.add(group)) stars.remove(group);
            prefs.edit().putStringSet("stars."+host,stars).apply(); overview();
        }));
        content.addView(controls);
        EditText filter=field("Filter recent articles ("+articles.size()+")","",1);
        content.addView(filter);
        List<Nntp.Article> shown=new ArrayList<>(articles);
        BaseAdapter adapter=list(shown,new Rows<Nntp.Article>(){
            public String title(Nntp.Article a){return a.subject;}
            public String detail(Nntp.Article a){return a.from+" · "+a.date;}
            public void open(Nntp.Article a){
                online("Reading article…",client->{
                    String text=client.body(group,a.number);
                    List<String> pages=articlePages(text);
                    return ()->showArticle(a,pages,0);
                });
            }
        });
        filter.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable s){
                String key=s.toString().toLowerCase(Locale.ROOT);
                shown.clear();
                for(Nntp.Article a:articles)
                    if((a.subject+" "+a.from).toLowerCase(Locale.ROOT).contains(key))shown.add(a);
                adapter.notifyDataSetChanged();
            }
        });
        page=3; updateBackHandler();
    }
    private static List<String> articlePages(String text){
        final int pageSize=16*1024;
        List<String> pages=new ArrayList<>();
        if(text.isEmpty())pages.add("");
        for(int start=0;start<text.length();){
            int end=Math.min(start+pageSize,text.length());
            if(end<text.length()){
                int newline=text.lastIndexOf('\n',end-1);
                if(newline>=start+pageSize/2)end=newline+1;
                else if(Character.isHighSurrogate(text.charAt(end-1)))end--;
            }
            pages.add(text.substring(start,end));
            start=end;
        }
        return pages;
    }
    private void showArticle(Nntp.Article article,List<String> pages,int index){
        screen(1,group);
        content.addView(button("‹ Articles",v->overview()));
        if(pages.size()>1){
            LinearLayout controls=row();
            Button previous=button("Previous",v->showArticle(article,pages,index-1));
            previous.setEnabled(index>0);
            controls.addView(previous,weight());
            TextView counter=label((index+1)+" / "+pages.size(),14,muted);
            counter.setGravity(Gravity.CENTER);
            controls.addView(counter,weight());
            Button next=button("Next",v->showArticle(article,pages,index+1));
            next.setEnabled(index+1<pages.size());
            controls.addView(next,weight());
            content.addView(controls);
        }
        ScrollView scroll=new ScrollView(this);
        LinearLayout panel=column();
        panel.addView(label(article.subject,21,ink));
        panel.addView(accentLabel(article.from+" · "+article.date,13));
        TextView body=label(pages.get(index),16,ink);
        body.setTextIsSelectable(true);
        panel.addView(body);
        scroll.addView(panel);
        content.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        page=4;
        updateBackHandler();
    }
    private static final class ListRow {
        final TextView title, subtitle;
        ListRow(TextView title,TextView subtitle){this.title=title;this.subtitle=subtitle;}
    }
    private interface Rows<T>{
        String title(T item);
        default String title(T item,int position){return title(item);}
        String detail(T item);
        void open(T item);
    }
    private <T> BaseAdapter list(List<T> items,Rows<T> rows){
        return list(items,rows,null);
    }
    private <T> BaseAdapter list(List<T> items,Rows<T> rows,View header){
        ListView list=new ListView(this);
        if(header!=null){
            list.addHeaderView(header,null,false);
            // ListView detaches the header when it scrolls out of view.
            bindAccent(list,()->{if(header.getParent()==null)refreshAccent(header);});
        }
        list.setDivider(new ColorDrawable(Color.TRANSPARENT));
        list.setDividerHeight(dp(6));
        list.setPadding(0,dp(8),0,dp(12));
        list.setClipToPadding(false);
        list.setDrawSelectorOnTop(true);
        BaseAdapter adapter=new BaseAdapter(){
            public int getCount(){return items.size();}
            public Object getItem(int i){return items.get(i);}
            public long getItemId(int i){return i;}
            public View getView(int i,View old,ViewGroup parent){
                T item=items.get(i);
                if(old==null){
                    LinearLayout panel=column();
                    panel.setBackground(shape(surface,18));
                    panel.setPadding(dp(16),dp(8),dp(16),dp(8));
                    TextView title=label("",17,ink);
                    title.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
                    title.setMaxLines(3);
                    title.setEllipsize(TextUtils.TruncateAt.END);
                    panel.addView(title);
                    TextView subtitle=accentLabel("",13);
                    panel.addView(subtitle);
                    panel.setTag(new ListRow(title,subtitle));
                    old=panel;
                }
                ListRow row=(ListRow)old.getTag();
                row.title.setText(rows.title(item,i));
                row.subtitle.setTextColor(accent);
                String sub=rows.detail(item);
                row.subtitle.setText(sub);
                row.subtitle.setVisibility(sub.isEmpty()?View.GONE:View.VISIBLE);
                return old;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p,v,i,id)->{int position=i-list.getHeaderViewsCount();
            if(job==null && position>=0 && position<items.size())rows.open(items.get(position));});
        content.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        return adapter;
    }
    private void configure(){
        LinearLayout form=column();
        form.setPadding(dp(22),0,dp(22),0);
        form.addView(label("Your indexer receives your searches. Use its HTTPS API address and a separate API key.",15,muted));
        EditText url=field("https://indexer.example/api",apiUrl,InputType.TYPE_TEXT_VARIATION_URI|1);
        EditText key=field("Indexer API key", "",InputType.TYPE_TEXT_VARIATION_PASSWORD|1);
        form.addView(url);spaced(form,key,10);
        new AlertDialog.Builder(this).setTitle("Newznab indexer").setView(form)
            .setNegativeButton("Cancel",null).setNeutralButton("Clear",(d,w)->{
                apiUrl="";indexer=null;results=null;source=Source.RECENT;search();
            }).setPositiveButton("Use for session",(d,w)->{
                try{
                    String address=url.getText().toString().trim();
                    indexer=new Indexer(address,key.getText().toString());
                    apiUrl=address;results=null;source=Source.NEWZNAB;search();
                }catch(IOException e){status.setText(e.getMessage());}
            }).show();
    }
    private List<String> searchGroups(){
        return groupNames.isEmpty()?SearchGroups.defaults(bookmarks()):Arrays.asList(groupNames.split(", "));
    }
    private void chooseGroups(){
        EditText field=field("Comma-separated newsgroups",String.join(", ",searchGroups()),
            InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setSingleLine(false);
        field.setMaxLines(8);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("Search up to 8 groups")
            .setView(field).setPositiveButton("Apply",null).setNegativeButton("Cancel",null)
            .setNeutralButton("Automatic",(d,w)->{groupNames="";localResults=null;search();}).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try{
                groupNames=String.join(", ",SearchGroups.parse(field.getText().toString()));
                localResults=null;dialog.dismiss();search();
            }catch(IOException e){field.setError(e.getMessage());}
        });
    }
    private void findRecent(String text,boolean refresh){
        if(!connected())return;
        if(text.isEmpty() || text.length()>200){status.setText("Enter 1–200 characters.");return;}
        searchText=text;
        List<String> names=searchGroups();
        HeaderSearch.Index cached=!refresh && names.equals(indexedGroups)?recentIndex:null;
        String server=host, login=user, secret=password;
        int tlsPort=port;
        runTask(cached==null?"Building recent file index…":"Searching recent files…",token->{
            HeaderSearch.Index index=cached;
            if(index==null){
                index=browse.recent(server,tlsPort,login,secret,names,refresh,name->runOnUiThread(()->{
                    if(generation==token)status.setText("Indexing "+name);
                }));
            }
            List<Nzb.Entry> found=index.search(text);
            HeaderSearch.Index completed=index;
            return ()->{
                indexedGroups=names;recentIndex=completed;localResults=found;
                search();
            };
        });
    }
    private void certificate(){
        if(!connected())return;
        EditText pin=field("Optional SHA-256 fingerprint",catalogPin,
                InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        String persistence=rememberedLogin ? "Verified overrides are saved with your sign-in."
                : "An override applies to this session only.";
        AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle("Verify catalog server")
            .setMessage("Leave blank to use the built-in fingerprint. Only enter a replacement confirmed by Eweka or NewsLazer. "+persistence)
            .setView(pin).setNegativeButton("Cancel",null)
            .setPositiveButton(rememberedLogin?"Verify and save":"Verify and apply",(d,w)->{
                String value=pin.getText().toString().replace(":","").replace(" ","").trim();
                if(!value.isEmpty() && !value.matches("[0-9a-fA-F]{64}")){
                    status.setText("Expected a 64-digit SHA-256 fingerprint.");return;
                }
                runTask("Checking catalog TLS without signing in...",token->{
                    try(javax.net.ssl.SSLSocket socket=CatalogTls.connect(value)){
                        return ()->applyCatalogPin(value,"Catalog certificate verified. No login sent.");
                    }
                });
            });
        if(!catalogPin.isEmpty())dialog.setNeutralButton("Reset",(d,w)->
                applyCatalogPin("","Using the built-in catalog fingerprint."));
        dialog.show();
    }
    private void applyCatalogPin(String value,String message){
        Runnable apply=()->{
            catalogPin=value;
            catalogResults=null;
            search();
            status.setText(message);
        };
        if(rememberedLogin && !value.equals(catalogPin)){
            runTask("Updating saved fingerprint…",false,token->{
                SavedLogin.write(this,host,port,user,password,value);
                return apply;
            });
        }else apply.run();
    }
    private void catalogSearch(String text,int page){
        if(!connected())return;
        if(text.isEmpty() || text.length()>200){status.setText("Enter 1 to 200 characters.");return;}
        catalogText=text;catalogResults=null;
        String h=host,u=user,p=password,pin=catalogPin;
        runTask("Searching all binary groups...",token->{
            List<CatalogXml.Result> found=browse.catalog(h,u,p,pin).search(text,page);
            return ()->{catalogResults=found;catalogPage=page;search();};
        });
    }
    private void catalogList(){
        if(catalogResults==null)return;
        status.setText(catalogResults.size()+" releases on page "+(catalogPage+1));
        if(catalogPage>0 || catalogResults.size()>=100){
            LinearLayout pages=row();
            if(catalogPage>0)pages.addView(button("Previous",v->catalogSearch(catalogText,catalogPage-1)),weight());
            if(catalogResults.size()>=100)pages.addView(button("Next",v->catalogSearch(catalogText,catalogPage+1)),weight());
            content.addView(pages);
        }
        list(catalogResults,new Rows<CatalogXml.Result>(){
            public String title(CatalogXml.Result item){return item.title;}
            public String detail(CatalogXml.Result item){
                return item.bytes>0?Formatter.formatFileSize(MainActivity.this,item.bytes):"Review files";
            }
            public void open(CatalogXml.Result item){
                String h=host,u=user,p=password,pin=catalogPin;
                confirmRelease(item.title,item.bytes,()->browse.catalog(h,u,p,pin).open(item));
            }
        });
    }
    private void search(){
        boolean catalog=source==Source.CATALOG;
        boolean newznab=source==Source.NEWZNAB;
        List<String> names=searchGroups();
        if(!names.equals(indexedGroups))localResults=null;
        screen(3,catalog?"Global search / All binary groups":newznab?"Newznab catalog":
                user.isEmpty()?"Sign in to search recent files":host+"  /  Recent files");
        LinearLayout modes=row();
        Button all=button("Global",v->{if(job==null){source=Source.CATALOG;search();}});
        Button recent=button("Recent",v->{if(job==null){source=Source.RECENT;search();}});
        Button extra=button("Newznab",v->{
            if(job!=null)return;
            if(indexer==null)configure();else{source=Source.NEWZNAB;search();}
        });
        modes.setBackground(shape(surface,28));
        modes.setPadding(dp(4),dp(4),dp(4),dp(4));
        Button active=catalog?all:newznab?extra:recent;
        active.setSelected(true);
        for(Button mode:new Button[]{all,recent,extra}){
            mode.setTextSize(14);
            mode.setPadding(dp(2),dp(6),dp(2),dp(6));
            bindAccent(mode,()->{
                mode.setTextColor(mode.isSelected()?accent:muted);
                mode.setBackground(ripple(mode.isSelected()?selection:Color.TRANSPARENT,24));
            });
        }
        if(Catalog.supports(host))modes.addView(all,weight());
        modes.addView(recent,weight());modes.addView(extra,weight());
        content.addView(modes);
        if(newznab)content.addView(button("Change indexer",v->configure()));
        LinearLayout line=row();
        EditText term=field("File or release name",catalog?catalogText:searchText,1);
        line.addView(term,weight());
        Button go=primary("Find",v->{
            if(job!=null)return;
            String value=term.getText().toString().trim();
            if(catalog)catalogSearch(value,0);
            else if(newznab){
                searchText=value;
                Indexer source=indexer;
                runTask("Searching the indexer…",token->{
                    List<Indexer.Result> found=source.search(value);
                    return ()->{results=found;search();};
                });
            }else findRecent(value,false);
        });
        term.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        term.setOnEditorActionListener((v,id,event)->go.performClick());
        beside(line,go,-2);spaced(content,line,12);
        if(catalog){
            content.addView(label("Experimental. Find sends your Eweka login and query to the NewsLazer catalog over verified TLS.",14,muted));
            content.addView(button("Catalog certificate",v->{
                catalogText=term.getText().toString();
                certificate();
            }));
            catalogList();
            return;
        }
        if(!newznab){
            LinearLayout options=row();
            options.addView(button("Groups ("+names.size()+")",v->chooseGroups()),weight());
            if(recentIndex!=null && names.equals(indexedGroups))
                options.addView(button("Refresh",v->findRecent(term.getText().toString().trim(),true)));
            content.addView(options);
            content.addView(label("Up to 2,000 recent headers per group. Search runs on this phone.",14,muted));
        }
        if(newznab && results!=null){
            status.setText(results.size()+" releases · Tap for download options");
            list(results,new Rows<Indexer.Result>(){
                public String title(Indexer.Result r){return r.title;}
                public String detail(Indexer.Result r){
                    return (r.bytes>0?Formatter.formatFileSize(MainActivity.this,r.bytes)+" · ":"")+r.date;
                }
                public void open(Indexer.Result r){
                    Indexer selected=indexer;
                    confirmRelease(r.title,r.bytes,()->selected.fetch(r));
                }
            });
        }else if(!newznab && localResults!=null){
            status.setText(localResults.size()+" files · "+recentIndex.groupCount()+"/"+names.size()+" groups indexed");
            if(localResults.isEmpty())content.addView(label("No complete files matched. Try fewer words or change groups.",16,muted));
            list(localResults,new Rows<Nzb.Entry>(){
                public String title(Nzb.Entry e){return e.name;}
                public String title(Nzb.Entry e,int i){return FileLabels.display(e.name,"",i+1);}
                public String detail(Nzb.Entry e){return e.segments.size()+" parts";}
                public void open(Nzb.Entry e){confirm(Collections.singletonList(e));}
            });
        }
    }
    private void files(){
        screen(2,"Select files to download");
        content.addView(label("NZB files",26,ink));
        content.addView(primary("Open NZB file",v->startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),PICK_FILE)));
        if(entries==null){
            LinearLayout empty=card();
            empty.addView(label("No files selected",20,ink));
            empty.addView(label("Open an NZB or use Search to find files. Downloads continue when you leave this screen.",16,muted));
            spaced(content,empty,16);
            return;
        }
        List<Nzb.Entry> pending=new ArrayList<>(entries);
        pending.removeAll(saved);
        if(!pending.isEmpty())content.addView(button("Download remaining ("+pending.size()+")",v->confirm(pending)));
        if(!saved.isEmpty())content.addView(button("Download full set again",v->confirm(entries)));
        list(entries,new Rows<Nzb.Entry>(){
            public String title(Nzb.Entry e){return e.name;}
            public String title(Nzb.Entry e,int i){return FileLabels.display(e.name,releaseTitle,i+1);}
            public String detail(Nzb.Entry e){
                return (saved.contains(e)?"Saved · ":"")+e.segments.size()+(e.segments.size()==1?" part":" parts")+
                    (e.bytes>0?" · "+Formatter.formatFileSize(MainActivity.this,e.bytes):"");
            }
            public void open(Nzb.Entry e){confirm(Collections.singletonList(e));}
        });
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==PICK_DOWNLOADS){
            if(result==RESULT_OK && data!=null && data.getData()!=null){
                Uri folder=data.getData();
                fileWorker.execute(()->{
                    try{
                        SavedDownload.link(getApplicationContext(),folder);
                        runOnUiThread(()->{
                            if(!isDestroyed())invalidateSavedFiles();
                        });
                    }catch(SecurityException | IllegalArgumentException error){
                        runOnUiThread(()->{
                            if(!isDestroyed() && destination==4)
                                status.setText("Choose the NewsLazer folder inside Download on this phone.");
                        });
                    }
                });
            }
            return;
        }
        if(request!=PICK_FILE || result!=RESULT_OK || data==null || data.getData()==null)return;
        Uri uri=data.getData();
        runTask("Reading NZB…",token->{
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null)throw new IOException("Cannot read this file.");
                List<Nzb.Entry> parsed=Nzb.parse(in);
                String title=nzbTitle(uri);
                return ()->{entries=parsed; releaseTitle=title; saved.clear(); files();};
            }
        });
    }
    private String nzbTitle(Uri uri){
        String column=android.provider.OpenableColumns.DISPLAY_NAME;
        try(android.database.Cursor cursor=getContentResolver().query(uri,new String[]{column},null,null,null)){
            if(cursor!=null && cursor.moveToFirst() && !cursor.isNull(0))
                return cursor.getString(0).replaceFirst("(?i)\\.nzb(?:\\.gz)?$","");
        }catch(IllegalArgumentException | SecurityException ignored){
            // A document provider may offer only the stream.
        }
        return "";
    }
    private interface DownloadAction {
        void start(boolean process,boolean extracted,boolean parity);
    }
    private static String downloadFolder(String title,String firstFile){
        String folder=FileLabels.folder(title,firstFile);
        if(!"Download".equals(folder))return folder;
        // Unnamed releases shouldn't all share one catch-all folder.
        return folder+" "+java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm.ss",Locale.ROOT));
    }
    private void confirmRelease(String title,long bytes,Callable<List<Nzb.Entry>> load){
        String folder=downloadFolder(title,"");
        String description="Entire release"+(bytes>0?" · "+Formatter.formatFileSize(this,bytes):"");
        Runnable review=()->openRelease(title,load,selected->files());
        downloadOptions(description,folder,review,(process,extracted,parity)->
            openRelease(title,load,selected->startDownload(selected,folder,process,extracted,parity)));
    }
    private void openRelease(String title,Callable<List<Nzb.Entry>> load,
                             java.util.function.Consumer<List<Nzb.Entry>> action){
        runTask("Reading file list…",token->{
            List<Nzb.Entry> found=load.call();
            if(found.isEmpty())throw new IOException("This release has no files.");
            return ()->{
                entries=found;
                releaseTitle=title;
                saved.clear();
                action.accept(found);
            };
        });
    }
    private void confirm(List<Nzb.Entry> queue){
        Nzb.Entry first=queue.get(0);
        int index=entries==null?-1:entries.indexOf(first);
        String title=index<0?"":releaseTitle;
        String folder=downloadFolder(title,first.name);
        String description=queue.size()==1?FileLabels.display(first.name,title,Math.max(1,index+1)):
                queue.size()+" files";
        downloadOptions(description,folder,null,(process,extracted,parity)->
                startDownload(queue,folder,process,extracted,parity));
    }
    private void downloadOptions(String description,String folder,Runnable review,DownloadAction action){
        LinearLayout options=column();
        options.setPadding(dp(22),dp(8),dp(22),dp(8));
        options.addView(label(description,16,ink));
        options.addView(label("Save to Download / NewsLazer /",14,muted));
        TextView destination=accentLabel(folder,17);
        destination.setTypeface(Typeface.DEFAULT_BOLD);
        options.addView(destination);
        options.addView(label("Allow space for temporary copies and extracted files.",14,muted));
        CheckBox process=new CheckBox(this);
        process.setChecked(true);
        process.setText("Repair with PAR2 and extract archives");
        CheckBox extracted=new CheckBox(this);
        extracted.setText("Keep only extracted files when extraction succeeds");
        CheckBox parity=new CheckBox(this);
        parity.setText("Download recovery volumes only when needed");
        options.addView(process);
        options.addView(extracted);
        options.addView(parity);
        process.setOnCheckedChangeListener((box,enabled)->{
            extracted.setEnabled(enabled);
            parity.setEnabled(enabled);
        });
        ScrollView scroll=new ScrollView(this);
        scroll.addView(options);
        AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle("Download options")
            .setView(scroll).setNegativeButton("Cancel",null)
            .setPositiveButton(TransferService.queued()>0?"Add to queue":"Download",(d,w)->{
                if(user.isEmpty()){
                    account();
                    status.setText("Connect, then return to "+(review==null?"Files":"Search")+" to download.");
                    return;
                }
                boolean processing=process.isChecked();
                action.start(processing,processing && extracted.isChecked(),processing && parity.isChecked());
            });
        if(review!=null)dialog.setNeutralButton("View files",(d,w)->review.run());
        dialog.show();
    }
    private void startDownload(List<Nzb.Entry> queue,String folder,boolean process,boolean extracted,boolean parity){
        try{
            browse.releaseConnection();
            TransferService.start(this,host,port,user,password,queue,folder,process,extracted,parity);
            downloads();
            if(checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED)
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},15);
        }catch(RuntimeException failure){status.setText("Could not start transfer. "+failure.getMessage());}
    }
    private LinearLayout transferPanel;
    private TextView transferTitle, transferDetail;
    private ProgressBar transferProgress;
    private Button cancelDownload, pauseDownloads, resumeDownloads, discardDownloads;
    private boolean wasDownloading;
    private Set<Nzb.Entry> handledCompletion=Collections.emptySet();
    private final ExecutorService fileWorker=Executors.newSingleThreadExecutor();
    private List<SavedDownload.Group> savedFilesSnapshot;
    private boolean linkedFolder, savedFilesDirty=true, fileScanFailed;
    private CancellationSignal fileScan;
    private Runnable renderSavedFiles;
    private View noSavedFiles;

    private void downloads(){
        if(destination==4 && renderSavedFiles!=null){
            updateDownloadPanel();
            requestSavedFiles();
            return;
        }
        screen(4,"Downloads / NewsLazer");
        LinearLayout header=column();
        LinearLayout heading=row();
        heading.addView(label("Downloads",26,ink),weight());
        heading.addView(button("Refresh",v->invalidateSavedFiles()));
        header.addView(heading);
        transferPanel=card();
        transferTitle=label("",17,ink);
        transferTitle.setMaxLines(2);
        transferTitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        transferPanel.addView(transferTitle);
        transferProgress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bindAccent(transferProgress,()->{
            transferProgress.setProgressTintList(ColorStateList.valueOf(accent));
            transferProgress.setIndeterminateTintList(ColorStateList.valueOf(accent));
        });
        spaced(transferPanel,transferProgress,6);
        transferDetail=label("",14,muted);
        transferPanel.addView(transferDetail);
        LinearLayout runningActions=row();
        cancelDownload=button("Stop current",v->TransferService.cancel());
        pauseDownloads=button("Pause queue",v->TransferService.pause());
        runningActions.addView(cancelDownload,weight());
        runningActions.addView(pauseDownloads,weight());
        transferPanel.addView(runningActions);
        resumeDownloads=button("Resume queue",v->resumeDownloads());
        discardDownloads=button("Discard queue",v->new AlertDialog.Builder(this)
                .setTitle("Discard download queue?")
                .setMessage("Queued items and their temporary data will be removed. Saved files stay in Downloads.")
                .setNegativeButton("Cancel",null)
                .setPositiveButton("Discard",(dialog,which)->{
                    try{TransferService.discard(this);}
                    catch(IllegalStateException failure){status.setText(failure.getMessage());}
                }).show());
        LinearLayout queueActions=row();
        queueActions.addView(resumeDownloads,weight());
        queueActions.addView(discardDownloads,weight());
        transferPanel.addView(queueActions);
        spaced(header,transferPanel,8);
        updateDownloadPanel();

        TextView count=label("Loading saved files…",16,muted);
        spaced(header,count,10);
        Button link=button("Link existing NewsLazer folder",v->
                startActivityForResult(SavedDownload.folderPicker(),PICK_DOWNLOADS));
        link.setVisibility(View.GONE);
        header.addView(link);
        LinearLayout empty=card();
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView mark=new ImageView(this);
        mark.setImageResource(R.drawable.nav_downloads);
        mark.setScaleType(ImageView.ScaleType.CENTER);
        bindAccent(mark,()->{
            mark.setColorFilter(accent);
            mark.setBackground(shape(selection,28));
        });
        empty.addView(mark,dp(56),dp(56));
        noSavedFiles=empty;
        empty.addView(label("No completed downloads",20,ink));
        TextView hint=label("Completed files appear here after verification and saving.",15,muted);
        hint.setGravity(Gravity.CENTER);
        empty.addView(hint);
        empty.addView(primary("Go to Files",v->files()));
        empty.addView(button("Search",v->search()));
        empty.setVisibility(View.GONE);
        spaced(header,empty,8);

        List<SavedDownload.Group> items=new ArrayList<>();
        BaseAdapter adapter=list(items,new Rows<SavedDownload.Group>(){
            public String title(SavedDownload.Group item){return item.folder;}
            public String title(SavedDownload.Group item,int i){
                return item.folder.isEmpty()?FileLabels.display(item.files.get(0).name,"",i+1):item.folder;
            }
            public String detail(SavedDownload.Group item){
                int size=item.files.size();
                String prefix=item.folder.isEmpty()?"":"Folder · "+size+(size==1?" file · ":" files · ");
                return prefix+Formatter.formatFileSize(MainActivity.this,item.bytes)+"  ·  "+
                    android.text.format.DateUtils.formatDateTime(MainActivity.this,item.files.get(0).addedMillis,
                        android.text.format.DateUtils.FORMAT_SHOW_DATE|android.text.format.DateUtils.FORMAT_SHOW_TIME);
            }
            public void open(SavedDownload.Group item){
                if(item.folder.isEmpty())item.files.get(0).open(MainActivity.this);
                else showFolder(item);
            }
        },header);
        renderSavedFiles=()->{
            items.clear();
            if(savedFilesSnapshot!=null)items.addAll(savedFilesSnapshot);
            if(fileScanFailed)count.setText("Couldn’t load saved files. Tap Refresh to retry.");
            else if(savedFilesSnapshot==null)count.setText("Loading saved files…");
            else count.setText("Completed downloads · "+items.size());
            link.setVisibility(savedFilesSnapshot!=null && !linkedFolder?View.VISIBLE:View.GONE);
            updateSavedEmptyState();
            adapter.notifyDataSetChanged();
        };
        renderSavedFiles.run();
        requestSavedFiles();
    }
    private void showFolder(SavedDownload.Group group){
        BaseAdapter files=new BaseAdapter(){
            public int getCount(){return group.files.size();}
            public SavedDownload getItem(int i){return group.files.get(i);}
            public long getItemId(int i){return i;}
            public View getView(int i,View old,ViewGroup parent){
                TextView name=old==null?label("",16,ink):(TextView)old;
                name.setPadding(dp(24),dp(12),dp(24),dp(12));
                name.setMinHeight(dp(52));
                SavedDownload file=getItem(i);
                name.setText(FileLabels.display(file.name,"",i+1)+"\n"+Formatter.formatFileSize(MainActivity.this,file.bytes));
                return name;
            }
        };
        new AlertDialog.Builder(this).setTitle(group.folder)
            .setAdapter(files,(dialog,i)->group.files.get(i).open(this))
            .setNegativeButton("Close",null).show();
    }
    private void updateSavedEmptyState(){
        if(noSavedFiles!=null){
            boolean empty=savedFilesSnapshot!=null && savedFilesSnapshot.isEmpty()
                    && !fileScanFailed && !TransferService.active();
            noSavedFiles.setVisibility(empty?View.VISIBLE:View.GONE);
        }
    }
    private void invalidateSavedFiles(){
        savedFilesDirty=true;
        if(destination==4)requestSavedFiles();
    }
    private void requestSavedFiles(){
        if(!savedFilesDirty || fileScan!=null || isDestroyed())return;
        savedFilesDirty=false;
        fileScanFailed=false;
        CancellationSignal signal=new CancellationSignal();
        fileScan=signal;
        Context app=getApplicationContext();
        fileWorker.execute(()->{
            try{
                List<SavedDownload> found=SavedDownload.load(app,signal);
                boolean linked=SavedDownload.includeLinkedFolder(app,found,signal);
                List<SavedDownload.Group> groups=SavedDownload.group(found);
                runOnUiThread(()->finishSavedFiles(groups,linked,signal));
            }catch(IOException | SecurityException | OperationCanceledException error){
                runOnUiThread(()->finishSavedFiles(null,false,signal));
            }
        });
    }
    private void finishSavedFiles(List<SavedDownload.Group> files,boolean linked,CancellationSignal signal){
        if(isDestroyed() || fileScan!=signal)return;
        fileScan=null;
        if(files!=null){
            savedFilesSnapshot=files;
            linkedFolder=linked;
        }
        fileScanFailed=files==null;
        if(destination==4){
            if(renderSavedFiles!=null)renderSavedFiles.run();
            requestSavedFiles();
        }
    }
    private void resumeDownloads(){
        if(!connected()){
            status.setText("Sign in with the account that started these downloads, then return to Downloads.");
            return;
        }
        try{
            browse.releaseConnection();
            TransferService.resume(this,host,port,user,password);
        }
        catch(IllegalStateException failure){status.setText(failure.getMessage());}
    }
    private void updateDownloadPanel(){
        wasDownloading=TransferService.active();
        updateSavedEmptyState();
        int queued=TransferService.queued();
        boolean paused=TransferService.paused();
        transferPanel.setVisibility(TransferService.message.isEmpty() && queued==0?View.GONE:View.VISIBLE);
        int percent=TransferService.progressPercent();
        String file=TransferService.currentFileName();
        String heading=TransferService.outcomeTitle;
        if(wasDownloading)heading=file.isEmpty()?"In progress":file;
        else if(paused && heading.isEmpty())heading="Queue paused";
        transferTitle.setText(heading);
        transferProgress.setVisibility(wasDownloading?View.VISIBLE:View.GONE);
        transferProgress.setIndeterminate(percent<0);
        if(percent>=0)transferProgress.setProgress(percent,true);
        String detail=(percent<0?"":percent+"%  ·  ")+TransferService.message;
        if(queued>0)detail+=(detail.isEmpty()?"":"\n")+queued+(queued==1?" queued download":" queued downloads");
        transferDetail.setText(detail);
        cancelDownload.setVisibility(wasDownloading?View.VISIBLE:View.GONE);
        pauseDownloads.setVisibility(wasDownloading && !paused?View.VISIBLE:View.GONE);
        resumeDownloads.setVisibility(!wasDownloading && paused && queued>0?View.VISIBLE:View.GONE);
        discardDownloads.setVisibility(!wasDownloading && queued>0?View.VISIBLE:View.GONE);
    }
    private void showTransfer(){
        transferStatus.setText(TransferService.message);
        boolean compact=destination!=4 && TransferService.active();
        transferStatus.setVisibility(compact?View.VISIBLE:View.GONE);
        stopTransfer.setVisibility(compact?View.VISIBLE:View.GONE);
        Set<Nzb.Entry> completed=TransferService.completed;
        boolean newCompletion=handledCompletion!=completed;
        handledCompletion=completed;
        boolean finished=wasDownloading && !TransferService.active();
        if(destination==4 && transferPanel!=null)updateDownloadPanel();
        else wasDownloading=TransferService.active();
        if(finished || newCompletion && !completed.isEmpty())invalidateSavedFiles();
        if(entries!=null && newCompletion && !completed.isEmpty()){
            boolean changed=false;
            for(Nzb.Entry entry:entries)
                if(completed.contains(entry))changed|=saved.add(entry);
            if(changed && page==2 && job==null)files();
        }
    }
    @Override protected void onStart(){
        super.onStart();
        TransferService.listener=this::showTransfer;
        showTransfer();
        if(destination==4)requestSavedFiles();
    }
    @Override protected void onStop(){
        TransferService.listener=null;
        savedFilesDirty=true;
        super.onStop();
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        if("SHOW_DOWNLOADS".equals(intent.getAction())){
            setIntent(intent);
            if(job!=null && cancel.getVisibility()==View.VISIBLE)stopJob();
            if(job==null)downloads();
        }
    }
    private interface Task{Runnable execute(int token)throws Exception;}
    private interface Online{Runnable execute(Nntp client)throws IOException;}
    private void online(String message,Online task){
        String server=host, login=user, secret=password;
        int tlsPort=port;
        runTask(message,token->browse.run(server,tlsPort,login,secret,task::execute));
    }
    private void runTask(String message,Task task){
        runTask(message,true,task);
    }
    private void runTask(String message,boolean cancellable,Task task){
        if(job!=null)return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(),0);
        status.setText(message); spinner.setVisibility(View.VISIBLE);
        cancel.setVisibility(cancellable?View.VISIBLE:View.GONE);
        int token=++generation;
        NetworkJob request=new NetworkJob();
        networkJob=request;
        job=worker.submit(()->{
            try{
                Runnable done=request.run(()->task.execute(token));
                runOnUiThread(()->{if(token==generation){idle();done.run();}});
            }catch(Exception e){
                runOnUiThread(()->{if(token==generation){
                    idle(); status.setText(e.getMessage()==null?"Request failed. Check your connection.":e.getMessage());
                }});
            }
        });
        updateBackHandler();
    }
    private void idle(){
        job=null; networkJob=null; spinner.setVisibility(View.GONE); cancel.setVisibility(View.GONE);
        updateBackHandler();
    }
    private void stopJob(){
        generation++;
        if(job!=null)job.cancel(true);
        if(networkJob!=null)networkJob.cancel();
        idle(); status.setText("Cancelled");
    }
    private android.window.OnBackInvokedCallback backHandler;
    private void updateBackHandler(){
        boolean intercept=job!=null || page==3 || page==4;
        if(intercept && backHandler==null){
            backHandler=this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backHandler);
        }else if(!intercept && backHandler!=null){
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backHandler);
            backHandler=null;
        }
    }
    private void handleBack(){
        if(job!=null){if(cancel.getVisibility()==View.VISIBLE)stopJob();}
        else if(page==4)overview();
        else if(page==3)groups();
    }
    @Override protected void onDestroy(){
        stopJob();
        browse.reset();
        worker.shutdownNow();
        if(fileScan!=null){
            CancellationSignal signal=fileScan;
            CompletableFuture.runAsync(signal::cancel);
        }
        fileWorker.shutdownNow();
        super.onDestroy();
    }
}
