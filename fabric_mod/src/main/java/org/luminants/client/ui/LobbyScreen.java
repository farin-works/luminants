package org.luminants.client.ui;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.resources.Identifier;
import org.luminants.client.scene.PlayerScene;
import org.luminants.client.ui.core.*;
import org.luminants.client.ClientRuntime;
import org.luminants.client.net.BackendClient;
import org.luminants.client.net.BackendModels;
import org.luminants.client.net.ClientSnapshot;
import org.luminants.client.net.BackendError;
import org.luminants.client.match.MatchTransport;
import java.time.Instant;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.LinkedHashMap;
import java.util.Map;

public final class LobbyScreen extends Screen {
    private static final FontDescription FONT = new FontDescription.Resource(Identifier.fromNamespaceAndPath("luminants","inter"));
    private static final FontDescription BOLD = new FontDescription.Resource(Identifier.fromNamespaceAndPath("luminants","inter_bold"));
    private static final Identifier LOGO = Identifier.fromNamespaceAndPath("luminants","textures/logo.png");
    private static final String[] MODES = {"Vanilla End Game","Sumo","Boxing","UHC","Pot / NoDebuff"};
    private static final String[] DESCRIPTIONS = {"Дуэль с экипировкой выживания.", "Вытолкните соперника за пределы арены.", "Точная дистанция, ритм и контроль.", "Ограниченные ресурсы и регенерация.", "Зелья, контроль дистанции и выживание."};
    private static final String[] MODE_IDS = {"vanilla_end_game","sumo","boxing","uhc","pot_nodebuff"};
    private static boolean reducedPreference;
    private BackendClient backend;
    private ClientSnapshot snapshot = ClientSnapshot.disconnected();
    private List<BackendModels.Mode> modes = List.of();
    private List<BackendModels.Rating> ratings = List.of();
    private List<BackendModels.HistoryEntry> history = List.of();
    private List<BackendModels.LeaderboardEntry> leaderboard = List.of();
    private BackendModels.MatchDetails result;
    private UUID previousMatch = ClientRuntime.returningMatch();
    private UUID seenTerminalEvent;
    private long seenRevision = -1;
    private long queueMotionStart = System.nanoTime();
    private int offset, panelRequest, ticks;
    private boolean loading, permitPending, initialized, resultPending, reconnectPending, commandPending, hasNextPage;
    private String error = "", panelError = "", returnFocus = "";
    private final PlayerScene scene = new PlayerScene();
    private final MotionTimeline motion = new MotionTimeline();
    private CanvasTransform canvas;
    private UiLayout.Frames frames;
    private UiInput input;
    private final Map<String,Control> controls = new LinkedHashMap<>();
    private int selected = 2, outgoingMode = 2;
    private String panel = "";
    private boolean reduced = reducedPreference;
    private record Control(UiNode node, String label, Runnable action, boolean primary) {}
    public LobbyScreen() {
        super(Component.literal("Luminants"));
        motion.set("title", 1);
        motion.set("titlePhase", 2);
        motion.reducedMotion(reduced);
    }
    @Override protected void init() {
        try {
            backend = ClientRuntime.backend(minecraft);
            snapshot = backend.snapshot();
        } catch (RuntimeException failure) {
            backend = null;
            error = "Некорректная конфигурация подключения.";
        }
        rebuild();
        if (backend != null && !initialized) {
            initialized = true;
            loadModes();
            if (ready()) loadRatings();
        }
    }
    private boolean ready() { return snapshot.connection() == ClientSnapshot.Connection.READY; }
    private String modeId() { return MODE_IDS[selected]; }
    private void selectMode(int index) {
        if (index < 0 || index >= MODES.length || selected == index) return;
        outgoingMode = selected;
        selected = index;
        // Retarget the opacity from its current value; the title changes only
        // while fully masked, with the avatar remaining in place.
        motion.sequence("title", List.of(
                new MotionTimeline.Cue(0, 0, 120, MotionEasing.STANDARD),
                new MotionTimeline.Cue(1, 0, 120, MotionEasing.STANDARD)));
        motion.set("titlePhase", 0);
        motion.sequence("titlePhase", List.of(
                new MotionTimeline.Cue(1, 0, 120, MotionEasing.LINEAR),
                new MotionTimeline.Cue(2, 0, 120, MotionEasing.LINEAR)));
    }
    private void selectAuthoritativeMode(String id) {
        for (int i=0;i<MODE_IDS.length;i++) if (MODE_IDS[i].equals(id)) { selectMode(i); return; }
    }
    private String modeName(String id) {
        for (int i=0;i<MODE_IDS.length;i++) if(MODE_IDS[i].equals(id)) return MODES[i];
        return id;
    }
    private boolean enabledMode() {
        return modes.stream().anyMatch(m -> m.id().equals(modeId()) && m.enabled());
    }
    private String safeFailure(Throwable failure) {
        while (failure instanceof java.util.concurrent.CompletionException && failure.getCause()!=null) failure=failure.getCause();
        return failure instanceof BackendError b ? b.getMessage() : "Не удалось выполнить запрос. Повторите попытку.";
    }
    private <T> void receive(CompletableFuture<T> request, Consumer<T> success, Consumer<String> failure) {
        request.whenComplete((value, problem) -> minecraft.execute(() -> {
            if (minecraft.gui.screen()!=this) return;
            if (problem==null) success.accept(value); else failure.accept(safeFailure(problem));
        }));
    }
    private void loadModes() {
        receive(backend.modes(), value->{
            modes=value;
            if (snapshot.queue()==null && snapshot.match()==null && !enabledMode()) {
                for (int i=0;i<MODE_IDS.length;i++) {
                    final String id=MODE_IDS[i];
                    if (modes.stream().anyMatch(m->m.id().equals(id) && m.enabled())) {
                        selectMode(i);
                        break;
                    }
                }
            }
            rebuild();
        }, message->{error=message;rebuild();});
    }
    private void loadRatings() {
        if (snapshot.playerId()==null) return;
        receive(backend.ratings(snapshot.playerId()), value->{ratings=value.items();rebuild();}, message->{error=message;rebuild();});
    }
    private void command(Supplier<? extends CompletableFuture<?>> operation) {
        if(commandPending)return;
        commandPending=true;error="";rebuild();
        try {
            receive(operation.get(), unused->{commandPending=false;rebuild();},
                    message->{commandPending=false;error=message;rebuild();});
        } catch(RuntimeException problem) {
            commandPending=false;error=safeFailure(problem);rebuild();
        }
    }
    private void queueAction() {
        if(backend==null) return;
        if(!ready()) {
            if (reconnectPending || snapshot.connection()==ClientSnapshot.Connection.CONNECTING
                    || snapshot.connection()==ClientSnapshot.Connection.VERIFYING_SESSION) return;
            reconnectPending=true;error="";rebuild();
            receive(backend.reconnect(), unused->{reconnectPending=false;rebuild();},
                    message->{reconnectPending=false;error=message;rebuild();});
            return;
        }
        if(snapshot.isPending() || commandPending || snapshot.match()!=null) return;
        if(snapshot.queue()!=null) command(backend::leave);
        else if(enabledMode()) command(()->backend.join(modeId(),System.getProperty("luminants.region","local")));
    }
    private void loadPanel() {
        int request = ++panelRequest;
        panelError=""; loading=true; hasNextPage=false;
        if(backend==null || !ready()) {loading=false;panelError="Сначала подключитесь к платформе.";rebuild();return;}
        if(panel.equals("career") && snapshot.playerId()==null) {
            loading=false;panelError="Профиль пока не подтверждён сервером.";rebuild();return;
        }
        if(panel.equals("career")) {
            history=List.of();
            receive(backend.history(snapshot.playerId(),modeId(),7,offset),v->{if(request==panelRequest){
                        hasNextPage=v.items().size()>6;
                        history=v.items().subList(0,Math.min(6,v.items().size()));
                        loading=false;rebuild();}},
                    e->{if(request==panelRequest){panelError=e;loading=false;rebuild();}});
        } else if(panel.equals("rating")) {
            leaderboard=List.of();
            receive(backend.leaderboard(modeId(),7,offset),v->{if(request==panelRequest){
                        hasNextPage=v.items().size()>6;
                        leaderboard=v.items().subList(0,Math.min(6,v.items().size()));
                        loading=false;rebuild();}},
                    e->{if(request==panelRequest){panelError=e;loading=false;rebuild();}});
        } else loading=false;
    }
    private void fetchResult(UUID id) {
        fetchResult(id,false);
    }
    private void fetchResult(UUID id,boolean fromReplay) {
        if(backend==null || !ready() || id==null || resultPending) return;
        resultPending=true;
        receive(backend.match(id), value->{
            resultPending=false;
            if(List.of("FINISHED","CANCELLED","TECHNICAL_FAILURE").contains(value.status())) {
                // The gateway replays up to 30 minutes of events after login.
                // Reconcile a previously unseen terminal event without showing
                // an old match as though it just finished.
                if(fromReplay && (value.finishedAt()==null
                        || value.finishedAt().isBefore(Instant.now().minus(Duration.ofMinutes(5)))))return;
                result=value; previousMatch=null; ClientRuntime.acknowledgeResult(id); loadRatings(); open("result");
            }
        }, message->{resultPending=false;error=message;});
    }
    private void requestPermit() {
        if(permitPending || backend==null || !ready() || snapshot.match()==null || !snapshot.match().canRequestPermit())return;
        UUID match=snapshot.match().matchId(), player=snapshot.playerId();
        // A permit is one-use and short lived. Include time spent in the HTTP
        // request instead of starting its local expiry clock only on receipt.
        long requestedAt = System.nanoTime();
        permitPending=true;error="";rebuild();
        receive(backend.connectPermit(match), permit->{
            permitPending=false;
            if(!MatchTransport.begin(minecraft,this,permit,player,requestedAt)){error="Разрешение на подключение истекло или недействительно. Получите новое.";rebuild();}
        }, message->{permitPending=false;error=message;rebuild();});
    }
    private void changePage(int direction) {
        if(loading || !(panel.equals("career")||panel.equals("rating")))return;
        if(direction>0 && !hasNextPage || direction<0 && offset==0)return;
        offset=Math.max(0,offset+direction*6);
        loadPanel();rebuild();
    }
    @Override public void tick() {
        if(backend==null)return;
        ticks++;
        ClientSnapshot now=backend.snapshot();
        if(now.revision()!=seenRevision) {
            boolean wasReady=ready();
            if(now.queue()!=null && (snapshot.queue()==null
                    || !now.queue().ticket().equals(snapshot.queue().ticket()))) {
                queueMotionStart=System.nanoTime();
            }
            seenRevision=now.revision();snapshot=now;
            if(!wasReady && ready()){error="";loadModes();loadRatings(); if(panel.equals("career")||panel.equals("rating"))loadPanel();}
            if(now.queue()!=null && !panel.equals("career") && !panel.equals("rating")) selectAuthoritativeMode(now.queue().modeId());
            if(now.match()!=null) {
                selectAuthoritativeMode(now.match().modeId());
                previousMatch=now.match().matchId();
                ClientRuntime.rememberMatch(previousMatch);
                if("AWAITING_ACCEPTANCE".equals(now.match().status()) && !panel.equals("accept"))open("accept");
                if(now.match().canRequestPermit() && !panel.equals("connect"))open("connect");
            } else if(previousMatch!=null && ready()) {
                if(panel.equals("accept")||panel.equals("connect"))open("");
                fetchResult(previousMatch);
            } else if(ready() && now.lastEventMatchId()!=null
                    && List.of("match.finished","match.cancelled","match.technical_failure").contains(now.lastEvent())
                    && !now.lastEventMatchId().equals(seenTerminalEvent)) {
                seenTerminalEvent=now.lastEventMatchId();
                if(!ClientRuntime.acknowledgedResult(seenTerminalEvent))fetchResult(seenTerminalEvent,true);
            }
            rebuild();
        }
        if(ticks%100==0 && ready()) {
            receive(backend.requestSnapshot(), unused->{}, message->{error=message;rebuild();});
            if(snapshot.match()==null && previousMatch!=null) fetchResult(previousMatch);
        }
        if(ticks%20==0 && panel.equals("accept"))rebuild();
    }
    private void rebuild() {
        String previous = input == null ? "" : input.focused().map(UiNode::id).orElse("");
        if (input != null) input.close();
        controls.clear();
        canvas = CanvasTransform.fit(Math.max(width,1), Math.max(height,1), Insets.NONE);
        frames = UiLayout.layout(canvas);
        UiNode root = new UiNode("root", new Rect(0,0,1920,1080));
        button(root,"play","Играть",new Rect(350,48,160,72),()->open(""),false);
        button(root,"career","Карьера",new Rect(530,48,180,72),()->open("career"),false);
        button(root,"rating","Рейтинг",new Rect(730,48,180,72),()->open("rating"),false);
        button(root,"settings","Настройки",new Rect(frames.compact()?1080:1240,48,250,72),()->open("settings"),false);
        button(root,"quit","Выход",new Rect(frames.compact()?1340:1500,48,130,72),()->minecraft.stop(),false);
        Rect hero=frames.hero();
        button(root,"mode","Выбрать режим",new Rect(hero.x(), 570, Math.min(360,hero.width()),64),()->open("modes"),false);
        controls.get("mode").node.enabled(snapshot.queue()==null && snapshot.match()==null
                && !snapshot.isPending() && !commandPending);
        String action = !ready() ? (snapshot.connection()==ClientSnapshot.Connection.CONNECTING || snapshot.connection()==ClientSnapshot.Connection.VERIFYING_SESSION ? "Подключение…" : "Переподключиться") : snapshot.queue()!=null ? "Отменить поиск" : "Найти матч";
        button(root,"queue",action,frames.primaryAction(),this::queueAction,true);
        controls.get("queue").node.enabled(backend!=null && !snapshot.isPending() && !commandPending && snapshot.match()==null &&
            !reconnectPending &&
            snapshot.connection()!=ClientSnapshot.Connection.CONNECTING && snapshot.connection()!=ClientSnapshot.Connection.VERIFYING_SESSION &&
            (!ready() || snapshot.queue()!=null || enabledMode()));
        input = new UiInput(root);
        if (!panel.isEmpty()) {
            UiNode modal = new UiNode("modal",new Rect(0,0,1920,1080));
            if(!panel.equals("accept")&&!panel.equals("connect"))
                button(modal,"close","Закрыть",new Rect(1400,190,190,64),()->open(""),false);
            switch(panel) {
                case "accept" -> {
                    var match=snapshot.match();
                    if(match!=null) {
                        button(modal,"accept",match.selfAccepted()?"Принято":"Принять",
                                new Rect(670,700,280,72),()->command(()->backend.accept(match.matchId())),true);
                        button(modal,"decline","Отказаться",new Rect(970,700,280,72),()->command(()->backend.decline(match.matchId())),false);
                        controls.get("accept").node.enabled(ready()&&!snapshot.isPending()&&!commandPending&&match.acceptingAt(Instant.now()));
                        controls.get("decline").node.enabled(ready()&&!snapshot.isPending()&&!commandPending&&match.acceptingAt(Instant.now()));
                    }
                }
                case "connect" -> {
                    button(modal,"connect",permitPending?"Подключение…":"Войти в матч",new Rect(685,700,550,72),this::requestPermit,true);
                    controls.get("connect").node.enabled(!permitPending && ready());
                }
                case "career","rating" -> {
                    button(modal,"prev","Назад",new Rect(350,810,220,62),()->changePage(-1),false);
                    button(modal,"next","Далее",new Rect(590,810,220,62),()->changePage(1),false);
                    button(modal,"reload","Обновить",new Rect(850,810,250,62),()->{loadPanel();rebuild();},false);
                    button(modal,"panel-mode","Сменить режим",new Rect(1120,810,440,62),()->{
                        for (int i=1;i<=MODE_IDS.length;i++) {
                            int next=(selected+i)%MODE_IDS.length;
                            if (modes.stream().anyMatch(m->m.id().equals(MODE_IDS[next])&&m.enabled())) {
                                selectMode(next);offset=0;loadPanel();rebuild();break;
                            }
                        }
                    },false);
                    controls.get("prev").node.enabled(!loading&&offset>0);
                    controls.get("next").node.enabled(!loading&&hasNextPage);
                    controls.get("reload").node.enabled(!loading);
                    controls.get("panel-mode").node.enabled(!loading&&modes.stream().filter(BackendModels.Mode::enabled).count()>1);
                }
                case "modes" -> {
                    for(int i=0;i<MODES.length;i++){
                        int mode=i;
                        button(modal,"mode"+i,MODES[i]+(selected==i?" · выбран":""),
                                new Rect(350,310+i*100,1220,76),()->{selectMode(mode);open("");},false);
                        controls.get("mode"+i).node.enabled(modes.stream().anyMatch(m->m.id().equals(MODE_IDS[mode])&&m.enabled()));
                    }
                }
                case "settings" -> {
                    button(modal,"reduced",reduced?"Движение: уменьшено":"Движение: обычное",new Rect(350,350,900,72),()->{reduced=!reduced;reducedPreference=reduced;motion.reducedMotion(reduced);rebuild();},false);
                    button(modal,"vanilla","Настройки Minecraft",new Rect(350,455,900,72),()->minecraft.gui.setScreen(new OptionsScreen(this,minecraft.options,false)),true);
                }
                default -> button(modal,"return","Вернуться в лобби",new Rect(350,700,500,72),()->open(""),true);
            }
            if((panel.equals("accept")||panel.equals("connect"))&&!ready()){
                button(modal,"reconnect",reconnectPending?"Подключение…":"Переподключиться",
                        new Rect(685,795,550,56),this::queueAction,false);
                controls.get("reconnect").node.enabled(backend!=null&&!reconnectPending
                        && snapshot.connection()!=ClientSnapshot.Connection.CONNECTING
                        && snapshot.connection()!=ClientSnapshot.Connection.VERIFYING_SESSION);
            }
            input.pushModal(modal);
        }
        Control old=controls.get(panel.isEmpty()&&!returnFocus.isEmpty()?returnFocus:previous);
        if(panel.isEmpty())returnFocus="";
        if(old!=null)input.focus(old.node);
    }
    private void open(String value){
        if(panel.isEmpty()&&!value.isEmpty()&&input!=null)returnFocus=input.focused().map(UiNode::id).orElse("");
        if(!panel.equals(value)){panelRequest++;offset=0;loading=false;panelError="";}
        panel=value;rebuild();
        if(value.equals("career")||value.equals("rating"))loadPanel();
    }
    private void button(UiNode parent,String id,String label,Rect bounds,Runnable action,boolean primary){
        UiNode node=new UiNode(id,bounds).focusable(true);parent.add(node);
        controls.put(id,new Control(node,label,action,primary));
    }
    private int x(double n){return (int)Math.round(canvas.toGuiX(n));}
    private int y(double n){return (int)Math.round(canvas.toGuiY(n));}
    private void rect(GuiGraphicsExtractor g,Rect r,int color){g.fill(x(r.x()),y(r.y()),x(r.right()),y(r.bottom()),color);}
    private Component label(String s,boolean bold){return Component.literal(s==null?"—":s).withStyle(style->style.withFont(bold?BOLD:FONT));}
    private void text(GuiGraphicsExtractor g,String value,double x,double y,double size,int color,boolean bold,double max){
        if(max<=0)return;
        Component content=label(value,bold);
        float scale=(float)Math.max(.65,size*canvas.scale()/11);
        // Keep long usernames and server messages readable: truncate rather than
        // reducing every glyph to a few pixels. The source string stays intact.
        double limit=max*canvas.scale();
        if(font.width(content)*scale>limit){
            String source=value==null?"—":value;
            int low=0,high=source.length();
            while(low<high){
                int mid=(low+high+1)/2;
                if(font.width(label(source.substring(0,mid)+"…",bold))*scale<=limit)low=mid;
                else high=mid-1;
            }
            int end=low;
            content=label(end==0?"…":source.substring(0,end)+"…",bold);
        }
        g.pose().pushMatrix();
        g.pose().translate(this.x(x),this.y(y));
        g.pose().scale(scale,scale);
        g.text(font,content,0,0,color,false);
        g.pose().popMatrix();
    }
    private void drawControl(GuiGraphicsExtractor g,Control c,int mx,int my){
        Rect r=c.node.worldBounds();
        boolean focus=input.focused().orElse(null)==c.node;
        boolean hover=c.node.enabled() && (panel.isEmpty()||c.node.parent().id().equals("modal"))
                && r.contains(canvas.toReferenceX(mx),canvas.toReferenceY(my));
        int color=!c.node.enabled()?0xff34343c:c.primary?Tokens.CTA_BG:(hover?0xff303038:Tokens.SURFACE_SOLID);
        rect(g,r,color);
        if(focus||hover)g.outline(x(r.x()),y(r.y()),x(r.right())-x(r.x()),y(r.bottom())-y(r.y()),focus?Tokens.ACCENT:Tokens.MUTED);
        text(g,c.label,r.x()+16,r.y()+r.height()/2-15,27,
                !c.node.enabled()?Tokens.MUTED:c.primary?Tokens.CTA_FG:Tokens.FG,true,r.width()-32);
    }
    private void drawCut(GuiGraphicsExtractor g,double x,double y,int color){
        // Stepped diagonal from the Luminants mark, reserved for selection and
        // queue status; the scene stays quiet when matchmaking is inactive.
        for(int step=0;step<5;step++)rect(g,new Rect(x+step*9,y+(4-step)*6,13,6),color);
    }
    @Override public void extractBackground(GuiGraphicsExtractor g,int mouseX,int mouseY,float partial){}
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mx,int my,float partial){
        if(canvas==null)return;
        g.fill(0,0,width,height,Tokens.BG);
        g.fillGradient(0,0,width,height,Tokens.GAME_ARENA_NEAR,Tokens.BG);
        Rect s=frames.scene();
        rect(g,new Rect(s.x()+40,s.y()+80,s.width()-80,s.height()-100),Tokens.GAME_ARENA_FAR);
        rect(g,new Rect(s.x()+80,s.y()+120,s.width()-160,s.height()-180),Tokens.GAME_ARENA_NEAR);
        rect(g,new Rect(0,0,1920,132),Tokens.BG);
        g.blit(LOGO,x(80),y(67),x(300),y(105),0,1,0,1);
        rect(g,new Rect(80,132,1760,2),0xff33333c);
        Rect hero=frames.hero();
        text(g,"РЕЙТИНГОВАЯ ДУЭЛЬ",hero.x(),220,22,Tokens.MUTED,true,hero.width());
        drawCut(g,hero.x(),267,Tokens.ACCENT);
        if(snapshot.queue()!=null || snapshot.match()!=null){
            double shift=snapshot.match()!=null?0:reduced?14:
                    14+12*Math.sin((System.nanoTime()-queueMotionStart)/1_000_000_000.0*2.5);
            drawCut(g,hero.x()+48+shift,267,Tokens.FG);
        }
        double titleProgress=motion.value("title");
        int titleIndex=motion.value("titlePhase")<1?outgoingMode:selected;
        int alpha=(int)(255*Math.max(0,Math.min(1,titleProgress)));
        g.enableScissor(x(hero.x()),y(290),x(hero.right()),y(405));
        text(g,MODES[titleIndex].toUpperCase(java.util.Locale.ROOT),hero.x(),310+24*(1-titleProgress),72,
                (Tokens.FG&0xffffff)|(alpha<<24),true,hero.width()-10);
        g.disableScissor();
        text(g,DESCRIPTIONS[selected],hero.x(),425,26,Tokens.MUTED,false,hero.width()-10);
        text(g,"Рейтинг режима",hero.x(),710,22,Tokens.MUTED,false,hero.width());
        var rating=ratings.stream().filter(r->r.modeId().equals(modeId())).findFirst().orElse(null);
        String ratingText=rating==null?"Нет подтверждённых данных":rating.tier()!=null&&rating.tier().calibrating()?"Калибровка · "+rating.elo()+" Elo":rating.elo()+" Elo · "+(rating.tier()==null?"":rating.tier().name());
        text(g,ratingText,hero.x(),753,28,Tokens.FG,true,hero.width());
        String status=switch(snapshot.connection()){
            case CONNECTING -> "Загрузка · подключение к платформе";
            case VERIFYING_SESSION -> "Проверка сессии Ely.by";
            case READY -> "Платформа подключена";
            case EXPIRED -> "Сессия истекла · переподключитесь";
            default -> "Сервер недоступен · подключение не установлено";
        };
        if(snapshot.queue()!=null) {
            var q=snapshot.queue();
            long elapsed=Math.max(0,Duration.between(q.joinedAt(),Instant.now()).toSeconds());
            text(g,"Поиск · "+modeName(q.modeId())+"  "+String.format(java.util.Locale.ROOT,"%02d:%02d",elapsed/60,elapsed%60),hero.x(),940,24,Tokens.ACCENT,true,hero.width());
        }
        String problem=!error.isEmpty()?error:snapshot.failure()!=null?snapshot.failure().message():status;
        text(g,problem,80,985,20,!error.isEmpty()||snapshot.failure()!=null?Tokens.DANGER:Tokens.MUTED,false,1500);
        Rect p=frames.profile();
        text(g,minecraft.getUser().getName(),p.x(),p.y(),frames.compact()?22:28,Tokens.FG,true,p.width());
        if(!frames.compact()){
            text(g,"ПРОФИЛЬ",p.x(),p.y()-42,18,Tokens.MUTED,true,p.width());
            var own=ratings.stream().filter(r->r.modeId().equals(modeId())).findFirst().orElse(null);
            if(own!=null){
                text(g,own.tier()==null?"Рейтинг подтверждён":own.tier().name(),p.x(),p.y()+56,22,Tokens.FG,true,p.width());
                text(g,own.matchesPlayed()+" матчей",p.x(),p.y()+103,21,Tokens.MUTED,false,p.width());
                text(g,own.wins()+" побед · "+own.losses()+" поражений",p.x(),p.y()+142,20,Tokens.MUTED,false,p.width());
            }
        }
        if(minecraft.isWindowActive()){
            Rect box=canvas.toGui(s);
            scene.extract(g,minecraft,(int)box.x(),(int)box.y(),(int)box.width(),(int)box.height(),reduced,snapshot.match()!=null&&snapshot.match().selfAccepted());
        } else scene.reset();
        for(Control c:controls.values())if(c.node.parent().id().equals("root"))drawControl(g,c,mx,my);
        if(!panel.isEmpty()){
            g.nextStratum();
            g.fill(0,0,width,height,0xd0000000);
            Rect dialog=(panel.equals("accept")||panel.equals("connect"))
                    ? new Rect(640,205,640,680) : new Rect(300,150,1320,780);
            rect(g,dialog,Tokens.BG);
            text(g,switch(panel){case "modes"->"Выбрать режим";case "settings"->"Настройки";case "career"->"Карьера";case "rating"->"Рейтинг";case "accept"->"Матч найден";case "connect"->"Подключение к матчу";case "result"->"Итог матча";default->"Нет соединения";},
                    dialog.x()+50,dialog.y()+60,48,Tokens.FG,true,dialog.width()-100);
            drawPanel(g);
            for(Control c:controls.values())if(c.node.parent().id().equals("modal"))drawControl(g,c,mx,my);
        }
    }
    private void drawPanel(GuiGraphicsExtractor g) {
        switch(panel) {
            case "accept" -> {
                var m=snapshot.match();
                if(m==null){text(g,"Ожидаем актуальное состояние матча.",690,440,26,Tokens.MUTED,false,540);return;}
                text(g,modeName(m.modeId()),690,350,46,Tokens.FG,true,540);
                long seconds=m.acceptDeadline()==null?0:Math.max(0,Duration.between(Instant.now(),m.acceptDeadline()).toSeconds());
                text(g,m.selfAccepted()?"Принято · ждём соперника":"Осталось "+seconds+" сек.",
                        690,440,30,Tokens.MUTED,false,540);
                if(!ready())text(g,"Соединение потеряно. Ожидайте восстановления.",690,530,24,Tokens.DANGER,false,540);
            }
            case "connect" -> {
                text(g,"Матч подтверждён сервером.",690,360,34,Tokens.FG,true,540);
                text(g,permitPending?"Получаем разрешение на вход…":error.isEmpty()?"Подключитесь к назначенной арене.":error,
                        690,450,26,Tokens.MUTED,false,540);
            }
            case "career","rating" -> {
                text(g,modeName(modeId())+" · страница "+(offset/6+1),350,290,24,Tokens.MUTED,false,1100);
                if(loading||!panelError.isEmpty()) {text(g,loading?"Загрузка…":panelError,350,390,30,Tokens.MUTED,false,1100);return;}
                if(panel.equals("career")) {
                    if(history.isEmpty())text(g,"История матчей пуста.",350,390,30,Tokens.MUTED,false,1100);
                    for(int i=0;i<history.size();i++){var row=history.get(i);text(g,(row.opponent()==null?"Соперник":row.opponent().nickname())+" · "+row.result()+" · "+(row.eloDelta()==null?"—":row.eloDelta()+" Elo"),350,350+i*65,28,Tokens.FG,false,1100);}
                } else {
                    if(leaderboard.isEmpty())text(g,"Нет данных рейтинга.",350,390,30,Tokens.MUTED,false,1100);
                    for(int i=0;i<leaderboard.size();i++){var row=leaderboard.get(i);text(g,row.rank()+".  "+row.nickname()+"     "+row.elo()+" Elo",350,350+i*65,28,Tokens.FG,false,1100);}
                }
            }
            case "result" -> {
                if(result==null)return;
                String verdict=switch(result.status()) {
                    case "CANCELLED" -> "Матч отменён";
                    case "TECHNICAL_FAILURE" -> "Технический исход";
                    case "FINISHED" -> result.winnerId()==null ? "Матч завершён"
                            : result.winnerId().equals(snapshot.playerId()) ? "Победа" : "Поражение";
                    default -> "Ожидание подтверждения";
                };
                text(g,modeName(result.modeId())+" · "+verdict,350,350,36,Tokens.FG,true,1100);
                String score=result.scoreA()==null||result.scoreB()==null?"Счёт не предоставлен":result.scoreA()+" : "+result.scoreB();
                text(g,score,350,430,56,Tokens.FG,true,1100);
                String eloResult=result.status().equals("TECHNICAL_FAILURE") ? "Рейтинг не изменён"
                        : result.eloDelta()==null ? "Изменение Elo не предоставлено"
                        : "Изменение Elo: "+result.eloDelta();
                text(g,eloResult,350,540,28,Tokens.MUTED,false,1100);
            }
        }
        if(snapshot.queue()!=null)text(g,"Поиск продолжается · "+modeName(snapshot.queue().modeId()),350,920,20,Tokens.ACCENT,true,1100);
    }
    @Override public boolean mouseClicked(MouseButtonEvent event,boolean doubleClick){
        if(input==null)return false;
        if(event.button()!=0)return input.hasModal();
        var target=input.pointerDownGui(canvas,event.x(),event.y());
        target.target().map(n->controls.get(n.id())).filter(c->c.node.enabled()).ifPresent(c->c.action.run());
        return target.consumed();
    }
    @Override public boolean mouseScrolled(double mx,double my,double scrollX,double scrollY){
        if(input==null || canvas==null)return false;
        if(!canvas.frame().contains(mx,my))return input.hasModal();
        double lx=canvas.toReferenceX(mx),ly=canvas.toReferenceY(my);
        if((panel.equals("career")||panel.equals("rating"))
                && new Rect(340,300,1240,480).contains(lx,ly)) {
            if(scrollY!=0)changePage(scrollY<0?1:-1);
            return true;
        }
        return input.scrollAt(lx,ly,-scrollY*72);
    }
    @Override public boolean keyPressed(KeyEvent event){
        if(input==null)return false;
        if(event.key()==258){input.traverse((event.modifiers()&1)!=0);return true;}
        if((event.key()==264||event.key()==265) && panel.equals("modes")){
            input.traverse(event.key()==265);return true;
        }
        if(event.key()==266 || event.key()==267){
            if(panel.equals("career")||panel.equals("rating")){
                changePage(event.key()==267?1:-1);return true;
            }
        }
        if(event.key()==257||event.key()==335){
            input.focused().map(n->controls.get(n.id())).filter(c->c.node.enabled())
                    .ifPresent(c->c.action.run());return true;
        }
        if(event.key()==256){
            if(!panel.isEmpty() && !panel.equals("accept") && !panel.equals("connect"))open("");
            return true;
        }
        return input.hasModal();
    }
    @Override public boolean shouldCloseOnEsc(){return false;}
    @Override public boolean isPauseScreen(){return false;}
    @Override public void removed(){
        scene.close();
        if(input!=null){input.close();input=null;}
        motion.cancelAll();
        motion.set("title",1);motion.set("titlePhase",2);outgoingMode=selected;
        panelRequest++;
        resultPending=false;permitPending=false;reconnectPending=false;commandPending=false;initialized=false;
    }
}
