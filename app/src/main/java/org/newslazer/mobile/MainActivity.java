package org.newslazer.mobile;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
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
    private static final int NAVY=0xff102c38, TEAL=0xff00685d, MUTED=0xff47616c,
            MINT=0xffc7f5e8, WHITE=Color.WHITE, PICK_FILE=11;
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
    private Future<?> job;
    private volatile int generation;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs=getSharedPreferences("reader", MODE_PRIVATE);
        host=prefs.getString("host","news.eweka.nl");
        source=Catalog.supports(host)?Source.CATALOG:Source.RECENT;
        port=prefs.getInt("port",563);
        root=column();
        LinearLayout banner=row();
        banner.setBackgroundColor(NAVY);
        banner.setPadding(dp(16),dp(10),dp(16),dp(10));
        TextView title=label("NewsLazer",23,WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        banner.addView(title,weight());
        banner.addView(label("MOBILE",12,MINT));
        root.addView(banner);
        LinearLayout bar=row();
        spinner=new ProgressBar(this);
        bar.addView(spinner,dp(22),dp(22));
        status=label("",14,MUTED);
        status.setPadding(dp(12),dp(6),dp(8),dp(6));
        bar.addView(status,weight());
        cancel=button("Cancel",v->stopJob());
        bar.addView(cancel);
        bar.setPadding(dp(8),0,dp(8),0);
        root.addView(bar);
        LinearLayout transfers=row();
        transferStatus=label("",14,TEAL);
        transferStatus.setPadding(dp(16),dp(6),dp(8),dp(6));
        transferStatus.setMaxLines(4);
        transfers.addView(transferStatus,weight());
        stopTransfer=button("Stop",v->TransferService.cancel());
        stopTransfer.setOnClickListener(v->TransferService.cancel());
        transfers.addView(stopTransfer);
        root.addView(transfers);
        content=column();
        content.setPadding(dp(16),0,dp(16),0);
        root.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        setContentView(root);
        idle();
        boolean showDownloads="SHOW_DOWNLOADS".equals(getIntent().getAction());
        if(showDownloads)files(); else account();
        restoreLogin(showDownloads);
    }

    private void restoreLogin(boolean showDownloads){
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
                    if(showDownloads)files(); else account();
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
        return t;
    }
    private Button button(String text,View.OnClickListener action){
        Button b=new Button(this);
        b.setAllCaps(false); b.setText(text); b.setTextSize(15);
        b.setTextColor(TEAL); b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(dp(10),0,dp(10),0);
        b.setBackgroundResource(android.R.drawable.list_selector_background);
        b.setOnClickListener(v->{if(job==null || v==cancel) action.onClick(v);});
        return b;
    }
    private Button primary(String text, View.OnClickListener action){
        Button b=button(text,action);
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(TEAL); bg.setCornerRadius(dp(10));
        b.setBackground(bg); b.setTextColor(WHITE);
        return b;
    }
    private EditText field(String hint,String value,int type){
        EditText e=new EditText(this);
        e.setSingleLine(true); e.setInputType(type); e.setHint(hint);
        e.setText(value); e.setTextSize(16); e.setSaveEnabled(false);
        e.setMinHeight(dp(50));
        return e;
    }
    private void screen(int index,String message){
        page=index==3?5:index;
        content.removeAllViews();
        status.setText(message);
        LinearLayout tabs=row();
        String[] names={"Account","Groups","Files","Search"};
        for(int i=0;i<names.length;i++){
            int n=i;
            Button tab=button(names[i],v->{if(n==0) account(); else if(n==1) groups(); else if(n==2) files(); else search();});
            tab.setPadding(0,0,0,0); tab.setTextSize(14);
            if(i==index) tab.setBackgroundColor(MINT);
            tabs.addView(tab,weight());
        }
        content.addView(tabs);
    }
    private void account(){
        screen(0,rememberedLogin?"Signed in  /  Saved on this phone":
                user.isEmpty()?"TLS connection":"Signed in  /  Session only");
        ScrollView scroll=new ScrollView(this);
        LinearLayout form=column();
        scroll.addView(form);
        content.addView(scroll);
        form.addView(label("Usenet account",25,NAVY));
        form.addView(label("Use your provider’s login over TLS.",15,MUTED));
        EditText server=field("Server",host,InputType.TYPE_TEXT_VARIATION_URI|1);
        EditText number=field("Port",""+port,InputType.TYPE_CLASS_NUMBER);
        EditText name=field("Username",user,InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|1);
        EditText secret=field("Password","",InputType.TYPE_TEXT_VARIATION_PASSWORD|1);
        LinearLayout address=row();
        address.addView(server,weight()); address.addView(number,dp(82),-2);
        form.addView(label("Server and TLS port",13,TEAL)); form.addView(address);
        form.addView(name); form.addView(secret);
        CheckBox remember=new CheckBox(this);
        remember.setText("Remember sign-in on this phone");
        remember.setChecked(rememberedLogin);
        form.addView(remember);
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
        catalogResults=null; catalogText=catalogPin=""; recentIndex=null;
        indexedGroups=Collections.emptyList(); indexer=null; results=null; localResults=null;
        apiUrl=groupNames=searchText=query=""; matches=null; articles=null; entries=null;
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
        search.addView(find); content.addView(search);
        term.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        term.setOnEditorActionListener((v,id,event)->find.performClick());
        LinearLayout line=row();
        line.addView(label(matches==null?"Saved groups":"Matches · "+matches.size()+(matches.size()==250?"+":""),20,NAVY),weight());
        if(matches!=null) line.addView(button("Saved",v->{matches=null;query="";groups();}));
        content.addView(line);
        List<String> items=matches==null?new ArrayList<>(bookmarks()):matches;
        if(items.isEmpty())content.addView(label(matches==null?"Search by name, then open a group to save it.":"No groups found.",16,MUTED));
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
                    return ()->{
                        screen(1,group);
                        content.addView(button("‹ Articles",v->overview()));
                        ScrollView scroll=new ScrollView(MainActivity.this);
                        LinearLayout panel=column();
                        panel.addView(label(a.subject,21,NAVY)); panel.addView(label(detail(a),13,TEAL));
                        TextView body=label(text,16,NAVY);
                        body.setTextIsSelectable(true); panel.addView(body);
                        scroll.addView(panel); content.addView(scroll);
                        page=4;
                    };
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
        page=3;
    }
    private interface Rows<T>{
        String title(T item);
        String detail(T item);
        void open(T item);
    }
    private <T> BaseAdapter list(List<T> items,Rows<T> rows){
        ListView list=new ListView(this);
        BaseAdapter adapter=new BaseAdapter(){
            public int getCount(){return items.size();}
            public Object getItem(int i){return items.get(i);}
            public long getItemId(int i){return i;}
            public View getView(int i,View old,ViewGroup parent){
                T item=items.get(i);
                LinearLayout panel=column();
                panel.setPadding(dp(6),dp(8),dp(6),dp(8));
                TextView title=label(rows.title(item),17,NAVY);
                title.setMaxLines(3); title.setEllipsize(TextUtils.TruncateAt.END);
                panel.addView(title);
                String sub=rows.detail(item);
                if(!sub.isEmpty())panel.addView(label(sub,13,TEAL));
                return panel;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p,v,i,id)->{if(job==null)rows.open(items.get(i));});
        content.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        return adapter;
    }
    private void configure(){
        LinearLayout form=column();
        form.setPadding(dp(22),0,dp(22),0);
        form.addView(label("Your indexer receives your searches. Use its HTTPS API address and a separate API key.",15,MUTED));
        EditText url=field("https://indexer.example/api",apiUrl,InputType.TYPE_TEXT_VARIATION_URI|1);
        EditText key=field("Indexer API key", "",InputType.TYPE_TEXT_VARIATION_PASSWORD|1);
        form.addView(url);form.addView(key);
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
                try(Nntp connection=new Nntp(server,tlsPort,login,secret)){
                    index=HeaderSearch.build(connection,names,name->runOnUiThread(()->{
                        if(generation==token)status.setText("Indexing "+name);
                    }));
                }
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
            List<CatalogXml.Result> found=Catalog.forAccount(h,u,p,pin).search(text,page);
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
                runTask("Opening release...",token->{
                    List<Nzb.Entry> found=Catalog.forAccount(h,u,p,pin).open(item);
                    return ()->{entries=found;saved.clear();files();};
                });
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
        (catalog?all:newznab?extra:recent).setBackgroundColor(MINT);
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
        line.addView(go);content.addView(line);
        if(catalog){
            content.addView(label("Experimental. Find sends your Eweka login and query to the NewsLazer catalog over verified TLS.",14,MUTED));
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
            content.addView(label("Up to 2,000 recent headers per group. Search runs on this phone.",14,MUTED));
        }
        if(newznab && results!=null){
            status.setText(results.size()+" releases · Tap to review files");
            list(results,new Rows<Indexer.Result>(){
                public String title(Indexer.Result r){return r.title;}
                public String detail(Indexer.Result r){
                    return (r.bytes>0?Formatter.formatFileSize(MainActivity.this,r.bytes)+" · ":"")+r.date;
                }
                public void open(Indexer.Result r){
                    runTask("Opening release…",token->{
                        List<Nzb.Entry> parsed=indexer.fetch(r);
                        return ()->{entries=parsed; saved.clear(); files();};
                    });
                }
            });
        }else if(!newznab && localResults!=null){
            status.setText(localResults.size()+" files · "+recentIndex.groupCount()+"/"+names.size()+" groups indexed");
            if(localResults.isEmpty())content.addView(label("No complete files matched. Try fewer words or change groups.",16,MUTED));
            list(localResults,new Rows<Nzb.Entry>(){
                public String title(Nzb.Entry e){return e.name;}
                public String detail(Nzb.Entry e){return e.segments.size()+" parts";}
                public void open(Nzb.Entry e){confirm(Collections.singletonList(e));}
            });
        }
    }
    private void files(){
        screen(2,"Downloads / NewsLazer");
        content.addView(label("NZB downloads",24,NAVY));
        content.addView(primary("Open NZB file",v->startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),PICK_FILE)));
        if(entries==null){
            content.addView(label("Choose an NZB or use Search to find files. Downloads continue when you leave this screen.",16,MUTED));
            return;
        }
        List<Nzb.Entry> pending=new ArrayList<>(entries);
        pending.removeAll(saved);
        if(!pending.isEmpty())content.addView(button("Download remaining ("+pending.size()+")",v->confirm(pending)));
        if(!saved.isEmpty())content.addView(button("Download full set again",v->confirm(entries)));
        list(entries,new Rows<Nzb.Entry>(){
            public String title(Nzb.Entry e){return e.name;}
            public String detail(Nzb.Entry e){
                return (saved.contains(e)?"Saved · ":"")+e.segments.size()+" parts · "+Formatter.formatFileSize(MainActivity.this,e.bytes);
            }
            public void open(Nzb.Entry e){confirm(Collections.singletonList(e));}
        });
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=PICK_FILE || result!=RESULT_OK || data==null || data.getData()==null)return;
        Uri uri=data.getData();
        runTask("Reading NZB…",token->{
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null)throw new IOException("Cannot read this file.");
                List<Nzb.Entry> parsed=Nzb.parse(in);
                return ()->{entries=parsed; saved.clear(); files();};
            }
        });
    }
    private void confirm(List<Nzb.Entry> queue){
        if(user.isEmpty()){
            account();
            status.setText("Connect, then return to Files to download.");
            return;
        }
        if(TransferService.active()){status.setText("Finish or stop the current transfer first.");return;}
        CheckBox process=new CheckBox(this);
        process.setChecked(true);
        process.setText("Repair with PAR2 and extract archives");
        new AlertDialog.Builder(this).setTitle("Save to Downloads?")
            .setMessage((queue.size()==1?queue.get(0).name:queue.size()+" files")+
                "\nOriginals are kept. Allow space for temporary copies and extracted files.")
            .setView(process).setNegativeButton("Cancel",null).setPositiveButton("Download",(d,w)->{
                try{
                    TransferService.start(this,host,port,user,password,queue,process.isChecked());
                    if(Build.VERSION.SDK_INT>=33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                            != android.content.pm.PackageManager.PERMISSION_GRANTED)
                        requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},15);
                }catch(RuntimeException failure){status.setText("Could not start transfer. "+failure.getMessage());}
            }).show();
    }
    private void showTransfer(){
        transferStatus.setText(TransferService.message);
        transferStatus.setVisibility(TransferService.message.isEmpty()?View.GONE:View.VISIBLE);
        stopTransfer.setVisibility(TransferService.active()?View.VISIBLE:View.GONE);
        if(entries!=null && saved.addAll(TransferService.completed)){
            saved.retainAll(entries);
            if(page==2 && job==null)files();
        }
    }
    @Override protected void onStart(){
        super.onStart();
        TransferService.listener=this::showTransfer;
        showTransfer();
    }
    @Override protected void onStop(){
        TransferService.listener=null;
        super.onStop();
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        if("SHOW_DOWNLOADS".equals(intent.getAction()) && job==null)files();
    }
    private interface Task{Runnable execute(int token)throws Exception;}
    private interface Online{Runnable execute(Nntp client)throws Exception;}
    private Nntp client()throws IOException{return new Nntp(host,port,user,password);}
    private void online(String message,Online task){
        runTask(message,token->{try(Nntp client=client()){return task.execute(client);}});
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
        job=worker.submit(()->{
            try{
                Runnable done=task.execute(token);
                runOnUiThread(()->{if(token==generation){idle();done.run();}});
            }catch(Exception e){
                runOnUiThread(()->{if(token==generation){
                    idle(); status.setText(e.getMessage()==null?"Request failed. Check your connection.":e.getMessage());
                }});
            }
        });
    }
    private void idle(){
        job=null; spinner.setVisibility(View.GONE); cancel.setVisibility(View.GONE);
    }
    private void stopJob(){
        generation++;
        if(job!=null)job.cancel(true);
        idle(); status.setText("Cancelled");
    }
    @Override public void onBackPressed(){
        if(job!=null){if(cancel.getVisibility()==View.VISIBLE)stopJob();}
        else if(page==4)overview();
        else if(page==3)groups();
        else super.onBackPressed();
    }
    @Override protected void onDestroy(){
        stopJob(); worker.shutdownNow(); super.onDestroy();
    }
}
