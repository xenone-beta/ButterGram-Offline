package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ButterGramOffline;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Stories.recorder.ButtonWithCounterView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/** Offline build: sheet of a collectible username (own: transfer / assign / sell, foreign: buy / offer). */
public class CollectibleUsernameSheet {

    private static final int[][] PALETTE = {
        {0xFFB5525F, 0xFF7A3340},
        {0xFFD84B4B, 0xFFA02A2A},
        {0xFF4DA36B, 0xFF2A7048},
        {0xFF4A90D9, 0xFF2A5FA3},
        {0xFF9C5BD6, 0xFF6A34A0},
        {0xFFE08B3C, 0xFFB4601A},
        {0xFF3DA3A8, 0xFF1F6F74},
        {0xFFD6659A, 0xFFA03A6C},
    };
    private static final String[] PALETTE_NAMES = {"Rose", "Red", "Green", "Blue", "Purple", "Orange", "Teal", "Pink"};

    public static int bgIndex(String name) {
        final int saved = ButterGramOffline.unameBgGet(name);
        if (saved >= 0 && saved < PALETTE.length) return saved;
        return Math.abs(name.toLowerCase().hashCode()) % PALETTE.length;
    }

    private static String gram(double g) {
        String s = String.format(Locale.US, "%.2f", g);
        s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }

    private static TextView text(Context c, String s, int sp, int color, boolean bold) {
        final TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(AndroidUtilities.bold());
        return t;
    }

    private static void toast(Context c, String s) {
        Toast.makeText(c, s, Toast.LENGTH_LONG).show();
    }

    public static void open(Context context, String rawName, Theme.ResourcesProvider rp) {
        final String name = rawName.replace("@", "");
        final int account = UserConfig.selectedAccount;
        final String[] info = ButterGramOffline.unameInfo(account, name);
        final long owner = Long.parseLong(info[0]);
        final long me = Long.parseLong(info[6]);
        final boolean mine = owner == me;
        final double value = Double.parseDouble(info[3]);
        final long date = Long.parseLong(info[4]);
        final double sale = Double.parseDouble(info[5]);

        final BottomSheet sheet = new BottomSheet(context, false, rp);
        sheet.fixNavigationBarKey(Theme.key_dialogBackground);

        final LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);

        final FrameLayout header = new FrameLayout(context);
        final int bi = bgIndex(name);
        final GradientDrawable gd = new GradientDrawable(GradientDrawable.Orientation.TL_BR, PALETTE[bi]);
        gd.setCornerRadii(new float[]{dp(16), dp(16), dp(16), dp(16), 0, 0, 0, 0});
        header.setBackground(gd);
        final LinearLayout hl = new LinearLayout(context);
        hl.setOrientation(LinearLayout.VERTICAL);
        hl.setGravity(Gravity.CENTER_HORIZONTAL);
        hl.addView(text(context, "@" + name, 36, Color.WHITE, true), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 16, 70, 16, 0));
        hl.addView(text(context, "Collectible username", 16, 0xCCFFFFFF, false), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 16, 4, 16, 0));
        if (owner != 0) {
            final TextView chip = text(context, "Assigned to " + info[1], 13, Color.WHITE, true);
            final GradientDrawable cg = new GradientDrawable();
            cg.setColor(0x33000000);
            cg.setCornerRadius(dp(14));
            chip.setBackground(cg);
            chip.setPadding(dp(12), dp(5), dp(12), dp(5));
            hl.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 16, 12, 16, 0));
        }
        header.addView(hl, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        final TextView menu = text(context, "\u22EE", 24, Color.WHITE, true);
        menu.setPadding(dp(14), dp(8), dp(14), dp(8));
        menu.setOnClickListener(v -> {
            final CharSequence[] items = new CharSequence[PALETTE_NAMES.length];
            for (int i = 0; i < items.length; i++) items[i] = PALETTE_NAMES[i];
            new AlertDialog.Builder(context, rp)
                .setTitle("Username background")
                .setItems(items, (d, w) -> {
                    ButterGramOffline.unameBgSet(name, w);
                    sheet.dismiss();
                    open(context, name, rp);
                })
                .show();
        });
        header.addView(menu, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP | Gravity.RIGHT, 0, 6, 4, 0));
        root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 230, Gravity.TOP));

        if (mine) {
            final LinearLayout actions = new LinearLayout(context);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            final String[][] defs = {{"\u21C4", "Transfer"}, {"\uD83D\uDC64", "Assign to\u2026"}, {"\uD83C\uDFF7", sale > 0 ? "Unlist" : "Sell"}};
            final Runnable[] acts = new Runnable[3];
            acts[0] = () -> pickProfile(context, rp, account, name, sheet);
            acts[1] = () -> {
                new AlertDialog.Builder(context, rp)
                    .setTitle("Assign @" + name)
                    .setMessage("Make @" + name + " the main username of this profile?")
                    .setPositiveButton("Assign", (d, w) -> {
                        final String err = ButterGramOffline.unameAction(account, "assign", name, "", "");
                        toast(context, err == null ? "@" + name + " assigned" : err);
                        sheet.dismiss();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            };
            acts[2] = () -> {
                if (sale > 0) {
                    final String err = ButterGramOffline.unameAction(account, "unsell", name, "", "");
                    toast(context, err == null ? "Removed from sale" : err);
                    sheet.dismiss();
                    return;
                }
                final EditText et = new EditText(context);
                et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
                et.setHint("Price in GRAM");
                et.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
                final LinearLayout box = new LinearLayout(context);
                box.setPadding(dp(24), dp(8), dp(24), 0);
                box.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
                new AlertDialog.Builder(context, rp)
                    .setTitle("Sell @" + name)
                    .setMessage("Buyers pay your price, you receive 98% after the fee.")
                    .setView(box)
                    .setPositiveButton("Sell", (d, w) -> {
                        final String err = ButterGramOffline.unameAction(account, "sell", name, et.getText().toString(), "");
                        toast(context, err == null ? "@" + name + " is listed" : err);
                        sheet.dismiss();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            };
            for (int i = 0; i < 3; i++) {
                final LinearLayout b = new LinearLayout(context);
                b.setOrientation(LinearLayout.VERTICAL);
                b.setGravity(Gravity.CENTER);
                final GradientDrawable bg = new GradientDrawable();
                bg.setColor(0x44000000);
                bg.setCornerRadius(dp(12));
                b.setBackground(bg);
                b.addView(text(context, defs[i][0], 22, Color.WHITE, false), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
                b.addView(text(context, defs[i][1], 12, Color.WHITE, false), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 0, 4, 0, 0));
                final Runnable act = acts[i];
                b.setOnClickListener(v -> act.run());
                actions.addView(b, LayoutHelper.createLinear(0, 64, 1f, i == 0 ? 12 : 4, 0, i == 2 ? 12 : 4, 0));
            }
            // actions sit on the colored background, below the header text
            final FrameLayout wrap = new FrameLayout(context);
            final GradientDrawable wg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, PALETTE[bi]);
            wrap.setBackground(wg);
            wrap.addView(actions, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 64, Gravity.TOP, 0, 0, 0, 12));
            root.addView(wrap, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 80, Gravity.TOP));
        }

        final LinearLayout table = new LinearLayout(context);
        table.setOrientation(LinearLayout.VERTICAL);
        final GradientDrawable tg = new GradientDrawable();
        tg.setColor(0x00000000);
        tg.setCornerRadius(dp(12));
        tg.setStroke(dp(1), 0x33888888);
        table.setBackground(tg);
        final int tc = Theme.getColor(Theme.key_dialogTextBlack, rp);
        final String fmt = new SimpleDateFormat("MMMM d, yyyy", Locale.US).format(new Date(date * 1000L));
        final ArrayList<String[]> rows = new ArrayList<>();
        rows.add(new String[]{"Owner", info[1]});
        rows.add(new String[]{"Purchased", fmt});
        rows.add(new String[]{"Bought for", "\u25C6 " + gram(value) + " \u2248$" + gram(value * 0.9)});
        if (sale > 0) rows.add(new String[]{"Listed for", "\u25C6 " + gram(sale) + " \u2248$" + gram(sale * 0.9)});
        for (int i = 0; i < rows.size(); i++) {
            final LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            row.addView(text(context, rows.get(i)[0], 15, tc, true), LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 0.4f));
            row.addView(text(context, rows.get(i)[1], 15, tc, false), LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 0.6f));
            table.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        root.addView(table, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 16, 14, 16, 0));

        if (!mine && owner != 0) {
            if (sale > 0) {
                final ButtonWithCounterView buy = new ButtonWithCounterView(context, rp).setRound();
                buy.setText("Buy for \u25C6 " + gram(sale), false);
                buy.setOnClickListener(v -> {
                    final String err = ButterGramOffline.unameAction(account, "buy", name, "", "");
                    toast(context, err == null ? "@" + name + " is yours" : err);
                    if (err == null) sheet.dismiss();
                });
                root.addView(buy, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP, 16, 14, 16, 0));
            }
            final ButtonWithCounterView offer = new ButtonWithCounterView(context, rp).setRound();
            if (sale > 0) offer.setNeutral();
            offer.setText("Offer to Buy", false);
            offer.setOnClickListener(v -> offerDialog(context, rp, account, name, sheet));
            root.addView(offer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP, 16, sale > 0 ? 8 : 14, 16, 0));
        }
        final ButtonWithCounterView copy = new ButtonWithCounterView(context, rp).setRound();
        if (!mine && owner != 0) copy.setNeutral();
        copy.setText("Copy Link", false);
        copy.setOnClickListener(v -> {
            AndroidUtilities.addToClipboard("https://t.me/" + name);
            toast(context, "Link copied");
            sheet.dismiss();
        });
        root.addView(copy, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP, 16, (!mine && owner != 0) ? 8 : 14, 16, 16));

        sheet.setCustomView(root);
        sheet.show();
    }

    private static void pickProfile(Context context, Theme.ResourcesProvider rp, int account, String name, BottomSheet sheet) {
        final ArrayList<String[]> list = ButterGramOffline.unameProfiles(account);
        if (list.isEmpty()) {
            toast(context, "No other local profiles to transfer to");
            return;
        }
        final CharSequence[] items = new CharSequence[list.size()];
        for (int i = 0; i < items.length; i++) items[i] = list.get(i)[1];
        new AlertDialog.Builder(context, rp)
            .setTitle("Transfer @" + name + " to")
            .setItems(items, (d, w) -> {
                final String err = ButterGramOffline.unameAction(account, "transfer", name, list.get(w)[0], "");
                toast(context, err == null ? "@" + name + " transferred" : err);
                sheet.dismiss();
            })
            .show();
    }

    private static void offerDialog(Context context, Theme.ResourcesProvider rp, int account, String name, BottomSheet sheet) {
        final int[] hours = {48};
        final LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        final int tc = Theme.getColor(Theme.key_dialogTextBlack, rp);
        final EditText et = new EditText(context);
        et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        et.setHint("GRAM to offer");
        et.setTextColor(tc);
        box.addView(et, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        final TextView recv = text(context, "The owner will receive 0 Grams.", 13, 0xFF888888, false);
        box.addView(recv, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT, 0, 6, 0, 0));
        final TextView dur = text(context, "Offer Duration: 48 Hours (tap to change)", 15, 0xFF3390EC, false);
        dur.setPadding(0, dp(14), 0, dp(6));
        dur.setOnClickListener(v -> {
            hours[0] = hours[0] == 48 ? 72 : hours[0] == 72 ? 24 : 48;
            dur.setText("Offer Duration: " + hours[0] + " Hours (tap to change)");
        });
        box.addView(dur, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                double g = 0;
                try {
                    g = Double.parseDouble(s.toString().replace(',', '.'));
                } catch (Exception ignore) {
                }
                recv.setText("The owner will receive " + gram(g * 0.98) + " Grams.");
            }
        });
        new AlertDialog.Builder(context, rp)
            .setTitle("Offer to Buy @" + name)
            .setView(box)
            .setPositiveButton("Offer", (d, w) -> {
                final String err = ButterGramOffline.unameAction(account, "offer", name, et.getText().toString(), String.valueOf(hours[0]));
                toast(context, err == null ? "Offer sent. Grams are held until the owner answers." : err);
                if (err == null) sheet.dismiss();
            })
            .setNegativeButton("Cancel", null)
            .show();
    }
}
