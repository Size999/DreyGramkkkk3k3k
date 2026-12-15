package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.transition.TransitionManager;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.PhoneFormat.PhoneFormat;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.MenuDrawable;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;

/**
 * DreyGram: gaveta (drawer) do menu hamburger.
 * - abre tocando no hamburger OU puxando da borda esquerda da lista de conversas;
 * - acompanha o dedo, fecha arrastando para a esquerda, tocando fora ou no botao voltar;
 * - mostra perfil, contas, Meu Perfil, Novo Grupo, Contatos, Chamadas, Recent chats,
 *   Mensagens Salvas e Configuracoes.
 */
public class DreyDrawer {

    private static final WeakHashMap<ActionBar, Boolean> attached = new WeakHashMap<>();
    private static final WeakHashMap<Window, Boolean> hooked = new WeakHashMap<>();
    private static WeakReference<BaseFragment> mainFragment;
    private static WeakReference<ActionBar> mainBar;
    private static Drawer open;

    private static final String PREF_ACCOUNTS = "dreyAccountsShown";
    private static final String DARK_THEME = "DreyGram \uD83D\uDC9C";
    // pendencias da conta que o proprio Telegram sinaliza com "!" nas configuracoes
    private static final String[] ATTENTION = {"VALIDATE_PHONE_NUMBER", "VALIDATE_PASSWORD",
            "SETUP_PASSWORD", "SETUP_LOGIN_EMAIL", "CHECK_PHONE_NUMBER", "CHECK_PASSWORD"};

    // estado do gesto de puxar pela borda
    private static boolean tracking, swiping;
    private static float downX, downY;
    private static int slop = 24;
    private static VelocityTracker velocity;
    private static Drawer swipeDrawer;

    // ------------------------------------------------------------------ hamburger

    public static void attach(BaseFragment fragment, ActionBar bar) {
        Bundle args = fragment.getArguments();
        // so na lista principal (nao no arquivo nem no seletor de encaminhar)
        if (bar == null || args != null && (args.getBoolean("onlySelect") || args.getInt("folderId") != 0)) {
            return;
        }
        mainFragment = new WeakReference<>(fragment);
        mainBar = new WeakReference<>(bar);
        hook(fragment.getParentActivity());
        if (attached.containsKey(bar)) {
            return;
        }
        attached.put(bar, true);
        MenuDrawable menu = new MenuDrawable();
        BackDrawable back = new BackDrawable(false);

        ViewTreeObserver.OnPreDrawListener sync = () -> {
            ImageView button = bar.getBackButton();
            Drawable now = button == null ? null : button.getDrawable();
            Drawable want = bar.isActionModeShowed() ? back : menu;
            // nao sobrescreve a seta que o proprio Telegram colocar (ex.: busca)
            if ((now == null || now == back || now instanceof MenuDrawable)
                    && (now != want || button.getVisibility() != View.VISIBLE)) {
                bar.setBackButtonDrawable(want);
                bar.getBackButton().setOnClickListener(v -> {
                    ImageView b = (ImageView) v;
                    if (b.getDrawable() == menu && !bar.isActionModeShowed()) {
                        show(fragment);
                    } else if (!bar.isActionModeShowed() && bar.isSearchFieldVisible()) {
                        bar.closeSearchField();
                    } else if (bar.actionBarMenuOnItemClick != null) {
                        bar.actionBarMenuOnItemClick.onItemClick(-1);
                    }
                });
            }
            return true;
        };
        bar.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                v.getViewTreeObserver().addOnPreDrawListener(sync);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                v.getViewTreeObserver().removeOnPreDrawListener(sync);
            }
        });
        if (bar.isAttachedToWindow()) {
            bar.getViewTreeObserver().addOnPreDrawListener(sync);
        }
        bar.invalidate();
    }

    private static void show(BaseFragment fragment) {
        Activity activity = fragment.getParentActivity();
        if (!(activity instanceof LaunchActivity) || open != null) {
            return;
        }
        Drawer drawer = new Drawer((LaunchActivity) activity);
        drawer.show();
        drawer.animateTo(1f);
    }

    // ------------------------------------------------- puxar pela borda esquerda

    /** Intercepta os toques da janela principal para abrir a gaveta puxando da borda. */
    private static void hook(Activity activity) {
        if (!(activity instanceof LaunchActivity)) {
            return;
        }
        final Window window = activity.getWindow();
        if (window == null || hooked.containsKey(window)) {
            return;
        }
        final Window.Callback original = window.getCallback();
        if (original == null) {
            return;
        }
        hooked.put(window, true);
        slop = ViewConfiguration.get(activity).getScaledTouchSlop();
        try {
            window.setCallback((Window.Callback) Proxy.newProxyInstance(DreyDrawer.class.getClassLoader(),
                    new Class<?>[]{Window.Callback.class}, (proxy, method, params) -> {
                        if (params != null && params.length == 1 && params[0] instanceof MotionEvent
                                && "dispatchTouchEvent".equals(method.getName())) {
                            MotionEvent ev = (MotionEvent) params[0];
                            boolean consumed;
                            try {
                                consumed = edge(ev, original);
                            } catch (Throwable t) {
                                // o gesto da gaveta nunca pode derrubar o app: solta o toque
                                stopSwipe();
                                consumed = false;
                            }
                            return consumed || original.dispatchTouchEvent(ev);
                        }
                        try {
                            return method.invoke(original, params);
                        } catch (InvocationTargetException e) {
                            throw e.getCause() != null ? e.getCause() : e;
                        }
                    }));
        } catch (Throwable t) {
            hooked.remove(window);
            return;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            // com navegacao por gestos, evita que a borda esquerda dispare o "voltar" do sistema
            View decor = window.getDecorView();
            decor.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> excludeEdge(v));
            excludeEdge(decor);
        }
    }

    private static void excludeEdge(View decor) {
        if (Build.VERSION.SDK_INT < 29) {
            return;
        }
        int h = decor.getHeight();
        if (h <= 0) {
            return;
        }
        int band = Math.min(dp(200), h);
        int top = Math.max(0, (int) (h * 0.62f) - band / 2);
        decor.setSystemGestureExclusionRects(
                Collections.singletonList(new Rect(0, top, dp(24), Math.min(h, top + band))));
    }

    private static boolean eligible() {
        BaseFragment f = mainFragment == null ? null : mainFragment.get();
        ActionBar b = mainBar == null ? null : mainBar.get();
        if (f == null || b == null || open != null || SharedConfig.appLocked) {
            return false;
        }
        if (!(f.getParentActivity() instanceof LaunchActivity)) {
            return false;
        }
        if (f.getParentLayout() == null || f.getParentLayout().getLastFragment() != f) {
            return false;
        }
        return b.isShown() && !b.isActionModeShowed() && !b.isSearchFieldVisible();
    }

    private static void stopSwipe() {
        tracking = false;
        swiping = false;
        swipeDrawer = null;
        if (velocity != null) {
            velocity.recycle();
            velocity = null;
        }
    }

    /** Devolve true quando o toque foi consumido pelo gesto da gaveta. */
    private static boolean edge(MotionEvent ev, Window.Callback original) {
        int action = ev.getActionMasked();
        if (swiping) {
            if (velocity != null) {
                velocity.addMovement(ev);
            }
            Drawer d = swipeDrawer;
            if (action == MotionEvent.ACTION_MOVE) {
                if (d != null) {
                    d.setProgress(ev.getX() / d.width);
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                float vx = 0;
                if (velocity != null) {
                    velocity.computeCurrentVelocity(1000);
                    vx = velocity.getXVelocity();
                }
                stopSwipe();
                if (d != null) {
                    d.settle(vx);
                }
            }
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            stopSwipe();
            if (ev.getX() <= dp(20) && eligible()) {
                tracking = true;
                downX = ev.getX();
                downY = ev.getY();
                velocity = VelocityTracker.obtain();
                velocity.addMovement(ev);
            }
            return false;
        }
        if (!tracking) {
            return false;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            velocity.addMovement(ev);
            float dx = ev.getX() - downX;
            float dy = ev.getY() - downY;
            if (Math.abs(dy) > slop && Math.abs(dy) > Math.abs(dx)) {
                stopSwipe();
                return false;
            }
            if (dx > slop && dx > Math.abs(dy)) {
                return startSwipe(ev, original);
            }
            return false;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_POINTER_DOWN) {
            stopSwipe();
        }
        return false;
    }

    private static boolean startSwipe(MotionEvent ev, Window.Callback original) {
        BaseFragment f = mainFragment == null ? null : mainFragment.get();
        Activity activity = f == null ? null : f.getParentActivity();
        if (!(activity instanceof LaunchActivity)) {
            stopSwipe();
            return false;
        }
        try {
            // quem estava recebendo o toque (lista, abas...) larga o gesto
            MotionEvent cancel = MotionEvent.obtain(ev);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            original.dispatchTouchEvent(cancel);
            cancel.recycle();
            Drawer d = new Drawer((LaunchActivity) activity);
            d.show();
            d.setProgress(ev.getX() / d.width);
            tracking = false;
            swiping = true;
            swipeDrawer = d;
            return true;
        } catch (Throwable t) {
            stopSwipe();
            return false;
        }
    }

    // ---------------------------------------------------------------- utilidades

    private static Typeface medium() {
        return Typeface.create("sans-serif-medium", Typeface.NORMAL);
    }

    private static TextView label(Context context, String text, int size, int color) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private static TextView badge(Context context, String text, int size) {
        TextView view = label(context, text, size, Theme.getColor(Theme.key_chats_unreadCounterText));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(12));
        shape.setColor(Theme.getColor(Theme.key_chats_unreadCounter));
        view.setBackground(shape);
        view.setGravity(Gravity.CENTER);
        view.setTypeface(medium());
        return view;
    }

    private static void callStatic(Class<?> c, String name) {
        try {
            c.getMethod(name).invoke(null);
        } catch (Throwable ignore) {
        }
    }

    private static boolean isDark() {
        try {
            Theme.ThemeInfo info = Theme.getActiveTheme();
            return info != null && info.isDark();
        } catch (Throwable t) {
            return true;
        }
    }

    private static ArrayList<Integer> activeAccounts() {
        ArrayList<Integer> accounts = new ArrayList<>();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                accounts.add(a);
            }
        }
        Collections.sort(accounts, (x, y) -> Integer.compare(
                UserConfig.getInstance(x).loginTime, UserConfig.getInstance(y).loginTime));
        return accounts;
    }

    private static int freeSlot() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.getInstance(a).isClientActivated()) {
                return a;
            }
        }
        return -1;
    }

    /** "!" ao lado de Configuracoes quando o Telegram tem alguma pendencia na conta. */
    private static boolean settingsAttention() {
        try {
            Object mc = MessagesController.getInstance(UserConfig.selectedAccount);
            Object set = mc.getClass().getField("pendingSuggestions").get(mc);
            if (set instanceof Collection) {
                for (String key : ATTENTION) {
                    if (((Collection<?>) set).contains(key)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return false;
    }

    private static List<?> allDialogs(Object mc) {
        try {
            Object all = mc.getClass().getMethod("getAllDialogs").invoke(mc);
            if (all instanceof List && !((List<?>) all).isEmpty()) {
                return (List<?>) all;
            }
        } catch (Throwable ignore) {
        }
        try {
            Object main = mc.getClass().getMethod("getDialogs", int.class).invoke(mc, 0);
            if (main instanceof List) {
                return (List<?>) main;
            }
        } catch (Throwable ignore) {
        }
        return Collections.emptyList();
    }

    private static List<TLRPC.Dialog> recentDialogs(int account) {
        ArrayList<TLRPC.Dialog> out = new ArrayList<>();
        try {
            Object mc = MessagesController.getInstance(account);
            for (Object o : new ArrayList<Object>(allDialogs(mc))) {
                if (!(o instanceof TLRPC.Dialog) || o instanceof TLRPC.TL_dialogFolder) {
                    continue;
                }
                TLRPC.Dialog d = (TLRPC.Dialog) o;
                if (d.last_message_date == 0 || DialogObject.isEncryptedDialog(d.id)) {
                    continue;
                }
                out.add(d);
            }
        } catch (Throwable ignore) {
        }
        Collections.sort(out, (x, y) -> Integer.compare(y.last_message_date, x.last_message_date));
        return out.size() > 25 ? new ArrayList<>(out.subList(0, 25)) : out;
    }

    // ----------------------------------------------------------------- a gaveta

    /** Tela cheia (scrim + painel lateral) dentro de um Dialog; acompanha o dedo. */
    static final class Drawer extends FrameLayout {

        final LaunchActivity launch;
        final Dialog dialog;
        final View scrim;
        final ScrollView scroll;
        final int width;
        float progress;

        private final int touchSlop;
        private LinearLayout content;
        private LinearLayout header;
        private LinearLayout accountsBlock;
        private Icon chevron;
        private boolean accountsShown;
        private int insetTop, insetBottom;

        private ValueAnimator animator;
        private boolean dragging;
        private float touchX, touchY, dragX, dragFrom;
        private VelocityTracker tracker;

        Drawer(LaunchActivity launch) {
            super(launch);
            this.launch = launch;
            touchSlop = ViewConfiguration.get(launch).getScaledTouchSlop();
            width = Math.min(dp(320), launch.getResources().getDisplayMetrics().widthPixels - dp(56));

            scrim = new View(launch);
            scrim.setBackgroundColor(0x99000000);
            addView(scrim, new FrameLayout.LayoutParams(-1, -1));

            scroll = new ScrollView(launch);
            scroll.setClickable(true);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            addView(scroll, new FrameLayout.LayoutParams(width, -1, Gravity.LEFT));

            dialog = new Dialog(launch, android.R.style.Theme_Translucent_NoTitleBar) {
                @Override
                public void onBackPressed() {
                    Drawer.this.close();
                }
            };

            accountsShown = MessagesController.getGlobalMainSettings()
                    .getBoolean(PREF_ACCOUNTS, activeAccounts().size() > 1);

            setOnApplyWindowInsetsListener((v, insets) -> {
                insetTop = insets.getSystemWindowInsetTop();
                insetBottom = insets.getSystemWindowInsetBottom();
                applyInsets();
                return insets;
            });
            build();
            setProgress(0f);
        }

        void show() {
            open = this;
            dialog.setContentView(this);
            dialog.setOnDismissListener(d -> {
                if (open == this) {
                    open = null;
                }
                cancelAnimator();
            });
            dialog.show();
            Window window = dialog.getWindow();
            if (window != null) {
                window.setLayout(-1, -1);
            }
        }

        // ---- movimento

        void setProgress(float p) {
            progress = Math.max(0f, Math.min(1f, p));
            scroll.setTranslationX(-width * (1f - progress));
            scrim.setAlpha(progress);
        }

        private void cancelAnimator() {
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
        }

        void animateTo(float target) {
            cancelAnimator();
            final boolean closeAfter = target <= 0f;
            ValueAnimator va = ValueAnimator.ofFloat(progress, target);
            va.setDuration((long) (70 + 200 * Math.abs(target - progress)));
            va.setInterpolator(new DecelerateInterpolator());
            va.addUpdateListener(a -> setProgress((Float) a.getAnimatedValue()));
            va.addListener(new AnimatorListenerAdapter() {
                private boolean canceled;

                @Override
                public void onAnimationCancel(Animator a) {
                    canceled = true;
                }

                @Override
                public void onAnimationEnd(Animator a) {
                    if (canceled) {
                        return;
                    }
                    animator = null;
                    if (closeAfter) {
                        dialog.dismiss();
                    }
                }
            });
            animator = va;
            va.start();
        }

        void close() {
            animateTo(0f);
        }

        /** Termina o gesto: abre ou fecha conforme a velocidade e a posicao. */
        void settle(float vx) {
            float target;
            if (Math.abs(vx) > dp(500)) {
                target = vx > 0 ? 1f : 0f;
            } else {
                target = progress >= 0.5f ? 1f : 0f;
            }
            animateTo(target);
        }

        // ---- toques dentro da gaveta

        private void newTracker(MotionEvent ev) {
            if (tracker != null) {
                tracker.recycle();
            }
            tracker = VelocityTracker.obtain();
            tracker.addMovement(ev);
        }

        private void beginDrag(MotionEvent ev) {
            dragging = true;
            dragX = ev.getX();
            dragFrom = progress;
            cancelAnimator();
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                touchX = ev.getX();
                touchY = ev.getY();
                dragging = false;
                newTracker(ev);
            } else if (action == MotionEvent.ACTION_MOVE && !dragging && tracker != null) {
                tracker.addMovement(ev);
                float dx = ev.getX() - touchX;
                float dy = ev.getY() - touchY;
                if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                    beginDrag(ev);
                }
            }
            return dragging;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action != MotionEvent.ACTION_DOWN) {
                if (tracker == null) {
                    newTracker(ev);
                } else {
                    tracker.addMovement(ev);
                }
            }
            if (action == MotionEvent.ACTION_DOWN) {
                touchX = ev.getX();
                touchY = ev.getY();
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (!dragging) {
                    float dx = ev.getX() - touchX;
                    float dy = ev.getY() - touchY;
                    if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                        beginDrag(ev);
                    }
                } else {
                    setProgress(dragFrom + (ev.getX() - dragX) / width);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                boolean wasDragging = dragging;
                dragging = false;
                float vx = 0;
                if (tracker != null) {
                    tracker.computeCurrentVelocity(1000);
                    vx = tracker.getXVelocity();
                    tracker.recycle();
                    tracker = null;
                }
                if (wasDragging) {
                    settle(vx);
                } else if (action == MotionEvent.ACTION_UP
                        && Math.abs(ev.getX() - touchX) < touchSlop && Math.abs(ev.getY() - touchY) < touchSlop
                        && ev.getX() > width * progress) {
                    cancelAnimator();
                    close();
                }
                return true;
            }
            return true;
        }

        // ---- conteudo

        private void applyInsets() {
            if (header != null) {
                header.setPadding(dp(16), insetTop + dp(14), dp(16), dp(12));
            }
            if (content != null) {
                content.setPadding(0, 0, 0, insetBottom + dp(8));
            }
        }

        void build() {
            scroll.removeAllViews();
            scroll.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

            content = new LinearLayout(launch);
            content.setOrientation(LinearLayout.VERTICAL);

            header = buildHeader();
            content.addView(header, new LinearLayout.LayoutParams(-1, -2));

            accountsBlock = new LinearLayout(launch);
            accountsBlock.setOrientation(LinearLayout.VERTICAL);
            for (int a : activeAccounts()) {
                View row = accountRow(a);
                if (row != null) {
                    accountsBlock.addView(row);
                }
            }
            if (freeSlot() >= 0) {
                Icon plus = new Icon(launch, Icon.PLUS, Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon));
                final int free = freeSlot();
                accountsBlock.addView(row(slot(plus, 24, 24), "Adicionar Conta", dp(50), null,
                        () -> go(() -> launch.presentFragment(new LoginActivity(free)))));
            }
            accountsBlock.addView(divider());
            accountsBlock.setVisibility(accountsShown ? View.VISIBLE : View.GONE);
            content.addView(accountsBlock, new LinearLayout.LayoutParams(-1, -2));

            content.addView(menuRow(Icon.PROFILE, "Meu Perfil", null, this::openProfile));
            content.addView(divider());
            content.addView(menuRow(Icon.GROUP, "Novo Grupo", null,
                    () -> present("GroupCreateActivity", new Bundle(), null)));
            content.addView(menuRow(Icon.CONTACTS, "Contatos", null,
                    () -> present("ContactsActivity", null, null)));
            content.addView(menuRow(Icon.CALLS, "Chamadas", null,
                    () -> present("CallLogActivity", null, null)));
            content.addView(menuRow(Icon.RECENT, "Recent chats", null, this::showRecent));
            content.addView(menuRow(Icon.SAVED, "Mensagens Salvas", null, this::openSaved));
            View attention = null;
            if (settingsAttention()) {
                attention = badge(launch, "!", 13);
                attention.setMinimumWidth(dp(22));
            }
            content.addView(menuRow(Icon.SETTINGS, "Configura\u00e7\u00f5es", attention,
                    () -> present("SettingsActivity", null, this::openProfile)));

            scroll.addView(content, new FrameLayout.LayoutParams(-1, -2));
            applyInsets();
        }

        private LinearLayout buildHeader() {
            int icon = Theme.getColor(Theme.key_actionBarDefaultIcon);
            int title = Theme.getColor(Theme.key_actionBarDefaultTitle);
            int selected = UserConfig.selectedAccount;
            TLRPC.User user = UserConfig.getInstance(selected).getCurrentUser();

            LinearLayout h = new LinearLayout(launch);
            h.setOrientation(LinearLayout.VERTICAL);
            h.setBackgroundColor(Theme.getColor(Theme.key_actionBarDefault));
            h.setOnClickListener(v -> toggleAccounts());

            FrameLayout top = new FrameLayout(launch);
            if (user != null) {
                AvatarDrawable placeholder = new AvatarDrawable();
                placeholder.setInfo(selected, user);
                BackupImageView image = new BackupImageView(launch);
                image.setRoundRadius(dp(32));
                image.getImageReceiver().setCurrentAccount(selected);
                image.setForUserOrChat(user, placeholder);
                top.addView(image, new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.LEFT | Gravity.TOP));
            } else {
                top.addView(new View(launch), new FrameLayout.LayoutParams(dp(64), dp(64), Gravity.LEFT | Gravity.TOP));
            }
            Icon sunMoon = new Icon(launch, isDark() ? Icon.SUN : Icon.MOON, icon);
            sunMoon.setPadding(dp(9), dp(9), dp(9), dp(9));
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor((icon & 0x00FFFFFF) | 0x26000000);
            sunMoon.setBackground(circle);
            sunMoon.setOnClickListener(v -> switchTheme(v));
            top.addView(sunMoon, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.RIGHT | Gravity.TOP));
            h.addView(top, new LinearLayout.LayoutParams(-1, -2));

            String name = "";
            String sub = "";
            if (user != null) {
                name = ContactsController.formatName(user.first_name, user.last_name);
                if (user.phone != null && user.phone.length() > 0) {
                    sub = PhoneFormat.getInstance().format("+" + user.phone);
                } else if (user.username != null && user.username.length() > 0) {
                    sub = "@" + user.username;
                }
            }
            LinearLayout names = new LinearLayout(launch);
            names.setOrientation(LinearLayout.VERTICAL);
            TextView nameView = label(launch, name, 17, title);
            nameView.setTypeface(medium());
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            names.addView(nameView, new LinearLayout.LayoutParams(-1, -2));
            TextView subView = label(launch, sub, 14, (title & 0x00FFFFFF) | 0xB3000000);
            subView.setSingleLine(true);
            subView.setEllipsize(TextUtils.TruncateAt.END);
            names.addView(subView, new LinearLayout.LayoutParams(-1, -2));

            chevron = new Icon(launch, Icon.CHEVRON, icon);
            chevron.setRotation(accountsShown ? 180f : 0f);

            LinearLayout bottom = new LinearLayout(launch);
            bottom.setGravity(Gravity.CENTER_VERTICAL);
            bottom.addView(names, new LinearLayout.LayoutParams(0, -2, 1f));
            bottom.addView(chevron, new LinearLayout.LayoutParams(dp(24), dp(24)));
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
            bp.topMargin = dp(12);
            h.addView(bottom, bp);
            return h;
        }

        private void toggleAccounts() {
            accountsShown = !accountsShown;
            MessagesController.getGlobalMainSettings().edit().putBoolean(PREF_ACCOUNTS, accountsShown).apply();
            TransitionManager.beginDelayedTransition(content);
            accountsBlock.setVisibility(accountsShown ? View.VISIBLE : View.GONE);
            chevron.animate().rotation(accountsShown ? 180f : 0f).setDuration(200).start();
        }

        /** Sol/lua: alterna entre o tema escuro do DreyGram e o tema claro. */
        private void switchTheme(View button) {
            try {
                Theme.ThemeInfo active = Theme.getActiveTheme();
                boolean dark = isDark();
                Theme.ThemeInfo target = dark ? Theme.getTheme("Blue") : Theme.getTheme(DARK_THEME);
                if (target == null && !dark) {
                    target = Theme.getTheme("Dark Blue");
                }
                if (target == null || target == active) {
                    return;
                }
                if (Theme.selectedAutoNightType != Theme.AUTO_NIGHT_TYPE_NONE) {
                    Theme.selectedAutoNightType = Theme.AUTO_NIGHT_TYPE_NONE;
                    callStatic(Theme.class, "saveAutoNightThemeConfig");
                    callStatic(Theme.class, "cancelAutoNightThemeCallbacks");
                }
                int[] pos = new int[2];
                button.getLocationInWindow(pos);
                pos[0] += button.getWidth() / 2;
                pos[1] += button.getHeight() / 2;
                // mesmos 6 argumentos que o proprio Telegram usa no botao sol/lua do menu:
                // tema, noite, posicao, accentId, vai-para-escuro, view de origem
                NotificationCenter.getGlobalInstance().postNotificationName(
                        NotificationCenter.needSetDayNightTheme, target, false, pos, -1, !dark, button);
                postDelayed(this::build, 350);
            } catch (Throwable t) {
                toast("DreyGram: nao foi possivel trocar o tema");
            }
        }

        // ---- linhas

        private View divider() {
            View line = new View(launch);
            line.setBackgroundColor(Theme.getColor(Theme.key_divider));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 1);
            lp.topMargin = dp(4);
            lp.bottomMargin = dp(4);
            line.setLayoutParams(lp);
            return line;
        }

        private View slot(View view, int w, int h) {
            FrameLayout box = new FrameLayout(launch);
            box.addView(view, new FrameLayout.LayoutParams(dp(w), dp(h), Gravity.LEFT | Gravity.CENTER_VERTICAL));
            return box;
        }

        private View row(View slot, String text, int height, View trailing, Runnable action) {
            LinearLayout row = new LinearLayout(launch);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), 0, dp(16), 0);
            row.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), 2));
            row.addView(slot, new LinearLayout.LayoutParams(dp(56), -2));

            TextView title = label(launch, text, 16, Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            title.setTypeface(medium());
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));

            if (trailing != null) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(22));
                lp.leftMargin = dp(8);
                row.addView(trailing, lp);
            }
            row.setOnClickListener(v -> action.run());
            row.setLayoutParams(new LinearLayout.LayoutParams(-1, height));
            return row;
        }

        private View menuRow(int icon, String text, View trailing, Runnable action) {
            Icon view = new Icon(launch, icon, Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon));
            return row(slot(view, 24, 24), text, dp(48), trailing, () -> go(action));
        }

        private View accountRow(int a) {
            TLRPC.User user = UserConfig.getInstance(a).getCurrentUser();
            if (user == null) {
                return null;
            }
            AvatarDrawable placeholder = new AvatarDrawable();
            placeholder.setInfo(a, user);
            BackupImageView image = new BackupImageView(launch);
            image.setRoundRadius(dp(18));
            image.getImageReceiver().setCurrentAccount(a);
            image.setForUserOrChat(user, placeholder);

            FrameLayout avatar = new FrameLayout(launch);
            avatar.addView(image, new FrameLayout.LayoutParams(dp(36), dp(36)));
            if (a == UserConfig.selectedAccount) {
                avatar.addView(checkBadge(), new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.RIGHT | Gravity.BOTTOM));
            }
            int unread = MessagesStorage.getInstance(a).getMainUnreadCount();
            View count = null;
            if (unread > 0) {
                TextView text = badge(launch, String.valueOf(unread), 12);
                text.setMinWidth(dp(23));
                text.setPadding(dp(7), 0, dp(7), 0);
                count = text;
            }
            return row(slot(avatar, 36, 36), ContactsController.formatName(user.first_name, user.last_name),
                    dp(50), count, () -> go(() -> {
                        if (a != UserConfig.selectedAccount) {
                            launch.switchToAccount(a, true);
                        }
                    }));
        }

        private View checkBadge() {
            FrameLayout box = new FrameLayout(launch);
            GradientDrawable shape = new GradientDrawable();
            shape.setShape(GradientDrawable.OVAL);
            shape.setColor(Theme.getColor(Theme.key_chats_unreadCounter));
            shape.setStroke(dp(2), Theme.getColor(Theme.key_windowBackgroundWhite));
            box.setBackground(shape);
            Icon tick = new Icon(launch, Icon.CHECK, Theme.getColor(Theme.key_chats_unreadCounterText));
            tick.setStrokeWidth(3f);
            box.addView(tick, new FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER));
            return box;
        }

        // ---- acoes

        private void toast(String text) {
            Toast.makeText(launch, text, Toast.LENGTH_SHORT).show();
        }

        /** Fecha a gaveta e so entao executa a acao. */
        private void go(Runnable action) {
            dialog.dismiss();
            try {
                action.run();
            } catch (Throwable t) {
                toast("DreyGram: nao foi possivel abrir");
            }
        }

        /** Abre um fragmento do Telegram pelo nome (se mudar de nome, usa o plano B). */
        private void present(String name, Bundle args, Runnable fallback) {
            try {
                Class<?> c = Class.forName("org.telegram.ui." + name);
                BaseFragment f;
                try {
                    f = (BaseFragment) c.getConstructor(Bundle.class).newInstance(args);
                } catch (NoSuchMethodException e) {
                    f = (BaseFragment) c.getConstructor().newInstance();
                }
                launch.presentFragment(f);
            } catch (Throwable t) {
                if (fallback != null) {
                    fallback.run();
                } else {
                    toast("DreyGram: nao foi possivel abrir " + name);
                }
            }
        }

        private void openProfile() {
            Bundle args = new Bundle();
            args.putLong("user_id", UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId());
            present("ProfileActivity", args, null);
        }

        private void openSaved() {
            Bundle args = new Bundle();
            args.putLong("user_id", UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId());
            present("ChatActivity", args, null);
        }

        // ---- Recent chats (folha de baixo com as conversas mais recentes)

        private void showRecent() {
            final int account = UserConfig.selectedAccount;
            final Dialog sheet = new Dialog(launch, android.R.style.Theme_Translucent_NoTitleBar);
            final int maxHeight = (int) (launch.getResources().getDisplayMetrics().heightPixels * 0.62f);

            FrameLayout root = new FrameLayout(launch);
            root.setBackgroundColor(0x66000000);
            root.setOnClickListener(v -> sheet.dismiss());

            LinearLayout panel = new LinearLayout(launch);
            panel.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            float r = dp(16);
            shape.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
            panel.setBackground(shape);
            panel.setClickable(true);
            panel.setPadding(0, 0, 0, insetBottom + dp(8));

            TextView title = label(launch, "Recent chats", 18, Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            title.setTypeface(medium());
            title.setPadding(dp(20), dp(18), dp(20), dp(10));
            panel.addView(title, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout items = new LinearLayout(launch);
            items.setOrientation(LinearLayout.VERTICAL);
            for (TLRPC.Dialog d : recentDialogs(account)) {
                View item = recentRow(account, d, sheet);
                if (item != null) {
                    items.addView(item);
                }
            }
            if (items.getChildCount() == 0) {
                TextView empty = label(launch, "Nenhuma conversa recente", 15,
                        Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon));
                empty.setPadding(dp(20), dp(12), dp(20), dp(20));
                items.addView(empty);
            }
            ScrollView list = new ScrollView(launch) {
                @Override
                protected void onMeasure(int widthSpec, int heightSpec) {
                    super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST));
                }
            };
            list.setVerticalScrollBarEnabled(false);
            list.addView(items, new FrameLayout.LayoutParams(-1, -2));
            panel.addView(list, new LinearLayout.LayoutParams(-1, -2));
            root.addView(panel, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

            panel.setTranslationY(dp(700));
            sheet.setContentView(root);
            sheet.show();
            Window window = sheet.getWindow();
            if (window != null) {
                window.setLayout(-1, -1);
            }
            panel.post(() -> {
                panel.setTranslationY(panel.getHeight());
                panel.animate().translationY(0f).setDuration(220).start();
            });
        }

        private View recentRow(int account, TLRPC.Dialog d, Dialog sheet) {
            MessagesController mc = MessagesController.getInstance(account);
            AvatarDrawable placeholder = new AvatarDrawable();
            BackupImageView image = new BackupImageView(launch);
            image.setRoundRadius(dp(20));
            image.getImageReceiver().setCurrentAccount(account);
            String name;
            if (d.id > 0) {
                TLRPC.User user = mc.getUser(d.id);
                if (user == null) {
                    return null;
                }
                name = d.id == UserConfig.getInstance(account).getClientUserId()
                        ? "Mensagens Salvas" : ContactsController.formatName(user.first_name, user.last_name);
                placeholder.setInfo(account, user);
                image.setForUserOrChat(user, placeholder);
            } else {
                TLRPC.Chat chat = mc.getChat(-d.id);
                if (chat == null) {
                    return null;
                }
                name = chat.title;
                placeholder.setInfo(account, chat);
                image.setForUserOrChat(chat, placeholder);
            }
            View count = null;
            if (d.unread_count > 0) {
                TextView text = badge(launch, String.valueOf(d.unread_count), 12);
                text.setMinWidth(dp(23));
                text.setPadding(dp(7), 0, dp(7), 0);
                count = text;
            }
            final long id = d.id;
            FrameLayout avatar = new FrameLayout(launch);
            avatar.addView(image, new FrameLayout.LayoutParams(dp(40), dp(40)));
            return row(slot(avatar, 40, 40), name == null ? "" : name, dp(56), count, () -> {
                sheet.dismiss();
                Bundle args = new Bundle();
                if (id > 0) {
                    args.putLong("user_id", id);
                } else {
                    args.putLong("chat_id", -id);
                }
                present("ChatActivity", args, null);
            });
        }
    }

    // ------------------------------------------------------------------- icones

    /** Icone vetorial desenhado em codigo (grade 24x24), sem depender de recursos do Telegram. */
    static final class Icon extends View {
        static final int PROFILE = 0, GROUP = 1, CONTACTS = 2, CALLS = 3, RECENT = 4, SAVED = 5,
                SETTINGS = 6, SUN = 7, MOON = 8, CHEVRON = 9, PLUS = 10, CHECK = 11;

        private static final String RING = "M12 2.4a9.6 9.6 0 1 0 0 19.2a9.6 9.6 0 1 0 0-19.2z";

        /** {tracos, preenchimentos} de cada icone. */
        static final String[][][] DATA = {
                /* PROFILE */ {{RING,
                        "M12 6.4a3.2 3.2 0 1 0 0 6.4a3.2 3.2 0 1 0 0-6.4z",
                        "M4.7 18.3C6.4 15.9 9 14.7 12 14.7S17.6 15.9 19.3 18.3"}, {}},
                /* GROUP */ {{"M9 5a3.2 3.2 0 1 0 0 6.4a3.2 3.2 0 1 0 0-6.4z",
                        "M2.8 19.8C3.1 16.5 5.6 14.6 9 14.6S14.9 16.5 15.2 19.8",
                        "M16.6 6.6a2.6 2.6 0 1 0 0 5.2a2.6 2.6 0 1 0 0-5.2z",
                        "M17 14.6c2.6.1 4.1 1.6 4.3 4.4"}, {}},
                /* CONTACTS */ {{"M12 4.3a3.7 3.7 0 1 0 0 7.4a3.7 3.7 0 1 0 0-7.4z",
                        "M8.7 14.4h6.6a3.5 3.5 0 0 1 0 7H8.7a3.5 3.5 0 0 1 0-7z"}, {}},
                /* CALLS */ {{"M22 16.92v3a2 2 0 0 1-2.18 2 19.79 19.79 0 0 1-8.63-3.07 19.5 19.5 0 0 1-6-6 "
                        + "19.79 19.79 0 0 1-3.07-8.67A2 2 0 0 1 4.11 2h3a2 2 0 0 1 2 1.72 12.84 12.84 0 0 0 .7 2.81 "
                        + "2 2 0 0 1-.45 2.11L8.09 9.91a16 16 0 0 0 6 6l1.27-1.27a2 2 0 0 1 2.11-.45 "
                        + "12.84 12.84 0 0 0 2.81.7A2 2 0 0 1 22 16.92z"}, {}},
                /* RECENT */ {{RING, "M12 6.8V12l3.4 2.2"}, {}},
                /* SAVED */ {{"M7.2 3h9.6A2.2 2.2 0 0 1 19 5.2V21l-7-4.3L5 21V5.2A2.2 2.2 0 0 1 7.2 3z",
                        "M9.4 8h5.2"}, {}},
                /* SETTINGS */ {{"M10.11 4.95L10.53 2.72L13.47 2.72L13.89 4.95L15.65 5.68L17.53 4.4L19.6 6.47"
                        + "L18.32 8.35L19.05 10.11L21.28 10.53L21.28 13.47L19.05 13.89L18.32 15.65L19.6 17.53"
                        + "L17.53 19.6L15.65 18.32L13.89 19.05L13.47 21.28L10.53 21.28L10.11 19.05L8.35 18.32"
                        + "L6.47 19.6L4.4 17.53L5.68 15.65L4.95 13.89L2.72 13.47L2.72 10.53L4.95 10.11L5.68 8.35"
                        + "L4.4 6.47L6.47 4.4L8.35 5.68z",
                        "M12 8.9a3.1 3.1 0 1 0 0 6.2a3.1 3.1 0 1 0 0-6.2z"}, {}},
                /* SUN */ {{"M19.6 12L21.9 12M17.37 17.37L19 19M12 19.6L12 21.9M6.63 17.37L5 19M4.4 12L2.1 12"
                        + "M6.63 6.63L5 5M12 4.4L12 2.1M17.37 6.63L19 5"},
                        {"M12 7.7a4.3 4.3 0 1 0 0 8.6a4.3 4.3 0 1 0 0-8.6z"}},
                /* MOON */ {{}, {"M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"}},
                /* CHEVRON */ {{"M6.5 9.5l5.5 5.5 5.5-5.5"}, {}},
                /* PLUS */ {{"M12 5.5v13M5.5 12h13"}, {}},
                /* CHECK */ {{"M6 12.6l4 4L18 8"}, {}},
        };

        private static final Path[][][] CACHE = new Path[DATA.length][][];

        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path[] strokes;
        private final Path[] fills;

        Icon(Context context, int type, int color) {
            super(context);
            Path[][] paths = paths(type);
            strokes = paths[0];
            fills = paths[1];
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.9f);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            fill.setStyle(Paint.Style.FILL);
            stroke.setColor(color);
            fill.setColor(color);
        }

        static Path[][] paths(int type) {
            if (CACHE[type] == null) {
                String[][] data = DATA[type];
                Path[][] out = new Path[2][];
                for (int k = 0; k < 2; k++) {
                    out[k] = new Path[data[k].length];
                    for (int j = 0; j < data[k].length; j++) {
                        out[k][j] = Svg.path(data[k][j]);
                    }
                }
                CACHE[type] = out;
            }
            return CACHE[type];
        }

        void setStrokeWidth(float grid) {
            stroke.setStrokeWidth(grid);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth() - getPaddingLeft() - getPaddingRight();
            float h = getHeight() - getPaddingTop() - getPaddingBottom();
            canvas.save();
            canvas.translate(getPaddingLeft(), getPaddingTop());
            canvas.scale(w / 24f, h / 24f);
            for (Path p : strokes) {
                canvas.drawPath(p, stroke);
            }
            for (Path p : fills) {
                canvas.drawPath(p, fill);
            }
            canvas.restore();
        }
    }

    // --------------------------------------------------- leitor de caminhos SVG

    /** Le "d" de um path SVG (M L H V C S A Z, absolutos e relativos) e monta um android.graphics.Path. */
    static final class Svg {
        private final String s;
        private int i;

        private Svg(String s) {
            this.s = s;
        }

        static Path path(String d) {
            return new Svg(d).run();
        }

        private void skip() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == ',' || c == '\n' || c == '\t' || c == '\r') {
                    i++;
                } else {
                    break;
                }
            }
        }

        private boolean more() {
            skip();
            return i < s.length();
        }

        private float num() {
            skip();
            int start = i;
            if (i < s.length() && (s.charAt(i) == '-' || s.charAt(i) == '+')) {
                i++;
            }
            boolean dot = false;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c >= '0' && c <= '9') {
                    i++;
                } else if (c == '.' && !dot) {
                    dot = true;
                    i++;
                } else {
                    break;
                }
            }
            return Float.parseFloat(s.substring(start, i));
        }

        private boolean flag() {
            skip();
            return s.charAt(i++) == '1';
        }

        private Path run() {
            Path p = new Path();
            float x = 0, y = 0, sx = 0, sy = 0, lcx = 0, lcy = 0;
            boolean lastCubic = false;
            char cmd = 0;
            while (more()) {
                char c = s.charAt(i);
                if (Character.isLetter(c)) {
                    cmd = c;
                    i++;
                } else if (cmd == 0) {
                    break;
                }
                boolean rel = Character.isLowerCase(cmd);
                boolean cubic = false;
                switch (Character.toUpperCase(cmd)) {
                    case 'M': {
                        float nx = num(), ny = num();
                        if (rel) {
                            nx += x;
                            ny += y;
                        }
                        p.moveTo(nx, ny);
                        x = sx = nx;
                        y = sy = ny;
                        cmd = rel ? 'l' : 'L';
                        break;
                    }
                    case 'L': {
                        float nx = num(), ny = num();
                        if (rel) {
                            nx += x;
                            ny += y;
                        }
                        p.lineTo(nx, ny);
                        x = nx;
                        y = ny;
                        break;
                    }
                    case 'H': {
                        float nx = num();
                        if (rel) {
                            nx += x;
                        }
                        p.lineTo(nx, y);
                        x = nx;
                        break;
                    }
                    case 'V': {
                        float ny = num();
                        if (rel) {
                            ny += y;
                        }
                        p.lineTo(x, ny);
                        y = ny;
                        break;
                    }
                    case 'C': {
                        float x1 = num(), y1 = num(), x2 = num(), y2 = num(), nx = num(), ny = num();
                        if (rel) {
                            x1 += x;
                            y1 += y;
                            x2 += x;
                            y2 += y;
                            nx += x;
                            ny += y;
                        }
                        p.cubicTo(x1, y1, x2, y2, nx, ny);
                        lcx = x2;
                        lcy = y2;
                        cubic = true;
                        x = nx;
                        y = ny;
                        break;
                    }
                    case 'S': {
                        float x2 = num(), y2 = num(), nx = num(), ny = num();
                        if (rel) {
                            x2 += x;
                            y2 += y;
                            nx += x;
                            ny += y;
                        }
                        float x1 = lastCubic ? 2 * x - lcx : x;
                        float y1 = lastCubic ? 2 * y - lcy : y;
                        p.cubicTo(x1, y1, x2, y2, nx, ny);
                        lcx = x2;
                        lcy = y2;
                        cubic = true;
                        x = nx;
                        y = ny;
                        break;
                    }
                    case 'A': {
                        float rx = num(), ry = num(), rot = num();
                        boolean large = flag(), sweep = flag();
                        float nx = num(), ny = num();
                        if (rel) {
                            nx += x;
                            ny += y;
                        }
                        arc(p, x, y, rx, ry, rot, large, sweep, nx, ny);
                        x = nx;
                        y = ny;
                        break;
                    }
                    case 'Z': {
                        p.close();
                        x = sx;
                        y = sy;
                        cmd = 0;
                        break;
                    }
                    default:
                        return p;
                }
                lastCubic = cubic;
            }
            return p;
        }

        private static double angle(double ux, double uy, double vx, double vy) {
            double a = Math.atan2(vy, vx) - Math.atan2(uy, ux);
            while (a > Math.PI) {
                a -= 2 * Math.PI;
            }
            while (a < -Math.PI) {
                a += 2 * Math.PI;
            }
            return a;
        }

        /** Arco SVG (parametrizacao por pontos) convertido em curvas de Bezier. */
        private static void arc(Path p, float x1, float y1, float rxIn, float ryIn, float rotDeg,
                                boolean large, boolean sweep, float x2, float y2) {
            double rx = Math.abs(rxIn), ry = Math.abs(ryIn);
            if (rx == 0 || ry == 0 || (x1 == x2 && y1 == y2)) {
                p.lineTo(x2, y2);
                return;
            }
            double phi = Math.toRadians(rotDeg);
            double cosP = Math.cos(phi), sinP = Math.sin(phi);
            double dx = (x1 - x2) / 2.0, dy = (y1 - y2) / 2.0;
            double x1p = cosP * dx + sinP * dy;
            double y1p = -sinP * dx + cosP * dy;
            double lam = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry);
            if (lam > 1) {
                double sq = Math.sqrt(lam);
                rx *= sq;
                ry *= sq;
            }
            double num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p;
            double den = rx * rx * y1p * y1p + ry * ry * x1p * x1p;
            double coef = (large == sweep ? -1 : 1) * Math.sqrt(Math.max(0, num / den));
            double cxp = coef * rx * y1p / ry;
            double cyp = -coef * ry * x1p / rx;
            double cx = cosP * cxp - sinP * cyp + (x1 + x2) / 2.0;
            double cy = sinP * cxp + cosP * cyp + (y1 + y2) / 2.0;
            double th = angle(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry);
            double dth = angle((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry);
            if (!sweep && dth > 0) {
                dth -= 2 * Math.PI;
            } else if (sweep && dth < 0) {
                dth += 2 * Math.PI;
            }
            int segs = Math.max(1, (int) Math.ceil(Math.abs(dth) / (Math.PI / 2) - 1e-3));
            double delta = dth / segs;
            double t = 4.0 / 3.0 * Math.tan(delta / 4);
            for (int k = 0; k < segs; k++) {
                double c1 = Math.cos(th), s1 = Math.sin(th);
                double th2 = th + delta;
                double c2 = Math.cos(th2), s2 = Math.sin(th2);
                double ax = c1 - t * s1, ay = s1 + t * c1;
                double bx = c2 + t * s2, by = s2 - t * c2;
                p.cubicTo(
                        (float) (cx + rx * ax * cosP - ry * ay * sinP), (float) (cy + rx * ax * sinP + ry * ay * cosP),
                        (float) (cx + rx * bx * cosP - ry * by * sinP), (float) (cy + rx * bx * sinP + ry * by * cosP),
                        (float) (cx + rx * c2 * cosP - ry * s2 * sinP), (float) (cy + rx * c2 * sinP + ry * s2 * cosP));
                th = th2;
            }
        }
    }
}
