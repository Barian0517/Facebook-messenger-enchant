package com.antigravity.messengerhook;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ModuleConfig.syncFromProvider(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#121212"));

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 64, 48, 64);

        TextView title = new TextView(this);
        title.setText("Messenger 防已讀 / 防撤回");
        title.setTextSize(22f);
        title.setTextColor(Color.WHITE);
        layout.addView(title);

        TextView sub = new TextView(this);
        sub.setText("目標版本：Messenger 590.0.0.61.199 (com.facebook.orca)");
        sub.setTextSize(13f);
        sub.setTextColor(Color.parseColor("#999999"));
        sub.setPadding(0, 8, 0, 32);
        layout.addView(sub);

        // Settings Card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(36, 28, 36, 28);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#1E1E1E"));
        cardBg.setCornerRadius(28f);
        card.setBackground(cardBg);

        Switch swAntiRead = makeSwitch("防已讀（攔截自動已讀回條）", ModuleConfig.antiReadEnabled);
        swAntiRead.setOnCheckedChangeListener((b, isChecked) -> {
            ModuleConfig.setAntiRead(this, isChecked);
            Toast.makeText(this, "防已讀已" + (isChecked ? "開啟" : "關閉"), Toast.LENGTH_SHORT).show();
        });
        card.addView(swAntiRead);

        Switch swAntiRecall = makeSwitch("防撤回（SQLite 本地記錄 + 右側 🚫 標記）", ModuleConfig.antiRecallEnabled);
        swAntiRecall.setPadding(0, 28, 0, 28);
        swAntiRecall.setOnCheckedChangeListener((b, isChecked) -> {
            ModuleConfig.setAntiRecall(this, isChecked);
            Toast.makeText(this, "防撤回已" + (isChecked ? "開啟" : "關閉"), Toast.LENGTH_SHORT).show();
        });
        card.addView(swAntiRecall);

        Switch swEphemeral = makeSwitch("保存限時相片（解除閱後即焚，永久可看可存）", ModuleConfig.saveEphemeralEnabled);
        swEphemeral.setPadding(0, 0, 0, 28);
        swEphemeral.setOnCheckedChangeListener((b, isChecked) -> {
            ModuleConfig.setSaveEphemeral(this, isChecked);
            Toast.makeText(this, "保存限時相片已" + (isChecked ? "開啟" : "關閉"), Toast.LENGTH_SHORT).show();
        });
        card.addView(swEphemeral);

        Switch swStickers = makeSwitch("解鎖貼圖商店「無法取得貼圖集」下載限制", ModuleConfig.unlockStickersEnabled);
        swStickers.setPadding(0, 0, 0, 28);
        swStickers.setOnCheckedChangeListener((b, isChecked) -> {
            ModuleConfig.setUnlockStickers(this, isChecked);
            Toast.makeText(this, "解鎖貼圖集下載已" + (isChecked ? "開啟" : "關閉"), Toast.LENGTH_SHORT).show();
        });
        card.addView(swStickers);

        Switch swFloat = makeSwitch("顯示應用內「一鍵已讀」懸浮按鈕", ModuleConfig.showFloatEnabled);
        swFloat.setOnCheckedChangeListener((b, isChecked) -> {
            ModuleConfig.setShowFloat(this, isChecked);
            Toast.makeText(this, "懸浮按鈕已" + (isChecked ? "開啟" : "關閉"), Toast.LENGTH_SHORT).show();
        });
        card.addView(swFloat);

        layout.addView(card);

        TextView desc = new TextView(this);
        desc.setPadding(0, 36, 0, 0);
        desc.setTextSize(14f);
        desc.setLineSpacing(8f, 1.15f);
        desc.setTextColor(Color.parseColor("#BBBBBB"));
        desc.setText(
                "使用說明：\n" +
                "1. 在 LSPosed 管理器啟用本模塊並勾選 Messenger (com.facebook.orca)。\n" +
                "2. 開關會透過 ContentProvider 即時同步至 Messenger，切回 Messenger 即可生效。\n" +
                "3. 防撤回會將所有載入的訊息自動存入本地 SQLite 資料庫；當訊息被收回時會從資料庫還原內容，並以原生回應表情模式在右側加上 🚫 標記。\n" +
                "4. 懸浮按鈕單擊可對當前對話發送已讀，長按可查看防撤回資料庫紀錄。"
        );
        layout.addView(desc);

        scroll.addView(layout);
        setContentView(scroll);
    }

    private Switch makeSwitch(String label, boolean checked) {
        Switch sw = new Switch(this);
        sw.setText(label);
        sw.setTextColor(Color.WHITE);
        sw.setTextSize(15f);
        sw.setChecked(checked);
        return sw;
    }
}
