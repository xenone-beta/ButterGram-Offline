package org.telegram.ui.Components;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ContactsActivity;
import org.telegram.ui.GroupCreateActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.LoginActivity;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.ChatActivity;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

/** Side menu (drawer) overlay: accounts, add account, shortcuts. Opened with an edge swipe. */
public class SideMenuView extends FrameLayout {

    public interface Host {
        INavigationLayout navigation();
        void closeMenu();
    }

    private final Host host;
    private final View scrim;
    private final LinearLayout panel;
    private final int panelWidth;

    public SideMenuView(Context context, Host host) {
        super(context);
        this.host = host;
        setTag("sidemenu");
        panelWidth = Math.min(dp(320), (int) (AndroidUtilities.displaySize.x * 0.84f));

        scrim = new View(context);
        scrim.setBackgroundColor(0x66000000);
        scrim.setOnClickListener(v -> host.closeMenu());
        addView(scrim, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        final ScrollView scroll = new ScrollView(context);
        scroll.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(0, AndroidUtilities.statusBarHeight, 0, AndroidUtilities.navigationBarHeight + dp(8));
        scroll.addView(panel, new ScrollView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        scroll.setTag("panel");
        addView(scroll, new LayoutParams(panelWidth, LayoutParams.MATCH_PARENT, Gravity.LEFT));
        build(context);
    }

    public int getPanelWidth() {
        return panelWidth;
    }

    public View getPanelView() {
        return (View) panel.getParent();
    }

    public View getScrim() {
        return scrim;
    }

    private void build(Context context) {
        final int cur = UserConfig.selectedAccount;
        final TLRPC.User me = UserConfig.getInstance(cur).getCurrentUser();

        final LinearLayout head = new LinearLayout(context);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(dp(18), dp(18), dp(18), dp(14));
        head.setBackgroundColor(Theme.getColor(Theme.key_avatar_backgroundActionBarBlue));
        final BackupImageView av = new BackupImageView(context);
        av.setRoundRadius(dp(32));
        final AvatarDrawable ad = new AvatarDrawable();
        ad.setInfo(me);
        av.setForUserOrChat(me, ad);
        head.addView(av, new LinearLayout.LayoutParams(dp(64), dp(64)));
        final TextView name = text(context, me == null ? "" : UserObject.getUserName(me), 17, true);
        name.setTextColor(Color.WHITE);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(name, lp(0, 10));
        final TextView phone = text(context, me == null || TextUtils.isEmpty(me.phone) ? "" : "+" + me.phone, 14, false);
        phone.setTextColor(0xCCFFFFFF);
        head.addView(phone, lp(0, 2));
        panel.addView(head, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (!UserConfig.isValidAccount(a)) continue;
            final int acc = a;
            final TLRPC.User u = UserConfig.getInstance(a).getCurrentUser();
            final LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(18), dp(8), dp(18), dp(8));
            row.setBackground(Theme.getSelectorDrawable(false));
            final BackupImageView ia = new BackupImageView(context);
            ia.setRoundRadius(dp(16));
            final AvatarDrawable iad = new AvatarDrawable();
            iad.setInfo(u);
            ia.setForUserOrChat(u, iad);
            row.addView(ia, new LinearLayout.LayoutParams(dp(32), dp(32)));
            final TextView t = text(context, u == null ? "" : UserObject.getUserName(u), 15, a == cur);
            t.setSingleLine();
            t.setEllipsize(TextUtils.TruncateAt.END);
            final LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
            tp.leftMargin = dp(16);
            row.addView(t, tp);
            if (a == cur) {
                final TextView dot = text(context, "✓", 16, true);
                dot.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText));
                row.addView(dot);
            }
            row.setOnClickListener(v -> {
                host.closeMenu();
                if (acc != UserConfig.selectedAccount && LaunchActivity.instance != null) {
                    LaunchActivity.instance.switchToAccount(acc, true);
                }
            });
            panel.addView(row, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)));
        }

        if (UserConfig.getActivatedAccountsCount() < UserConfig.MAX_ACCOUNT_COUNT) {
            panel.addView(item(context, getString(R.string.AddAccount), () -> {
                int free = -1;
                for (int a = UserConfig.MAX_ACCOUNT_COUNT - 1; a >= 0; a--) {
                    if (!UserConfig.getInstance(a).isClientActivated()) {
                        free = a;
                        break;
                    }
                }
                if (free >= 0) host.navigation().presentFragment(new LoginActivity(free));
            }));
        }
        panel.addView(divider(context));
        panel.addView(item(context, getString(R.string.NewGroup), () -> host.navigation().presentFragment(new GroupCreateActivity(new Bundle()))));
        panel.addView(item(context, getString(R.string.Contacts), () -> host.navigation().presentFragment(new ContactsActivity(null))));
        panel.addView(item(context, getString(R.string.SavedMessages), () -> {
            final Bundle args = new Bundle();
            args.putLong("user_id", UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId());
            host.navigation().presentFragment(new ChatActivity(args));
        }));
        panel.addView(item(context, getString(R.string.Settings), () -> host.navigation().presentFragment(new SettingsActivity())));
    }

    private View divider(Context context) {
        final View v = new View(context);
        v.setBackgroundColor(Theme.getColor(Theme.key_divider));
        final LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 1);
        p.topMargin = dp(6);
        p.bottomMargin = dp(6);
        v.setLayoutParams(p);
        return v;
    }

    private View item(Context context, String title, Runnable action) {
        final TextView t = text(context, title, 16, false);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(dp(18), 0, dp(18), 0);
        t.setBackground(Theme.getSelectorDrawable(false));
        t.setOnClickListener(v -> {
            host.closeMenu();
            AndroidUtilities.runOnUIThread(action, 150);
        });
        t.setLayoutParams(new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(48)));
        return t;
    }

    private static LinearLayout.LayoutParams lp(int l, int top) {
        final LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        p.leftMargin = dp(l);
        p.topMargin = dp(top);
        return p;
    }

    private static TextView text(Context context, String s, int sp, boolean bold) {
        final TextView t = new TextView(context);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sp);
        t.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        t.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        return t;
    }
}
