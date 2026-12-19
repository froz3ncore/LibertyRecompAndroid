package com.libertyrecomp;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

import java.util.Locale;

/** Rasterize the small touch vocabulary once using Android's Chinese font fallback. */
final class TouchLabels {
    private TouchLabels() {}

    private static final String[][] LABELS = {
        {"ON FOOT", "步行"}, {"ARMED", "持枪"}, {"CAR", "汽车"}, {"BIKE", "摩托"},
        {"HELI", "直升机"}, {"BOAT", "船只"}, {"PASSENGER", "乘客"},
        {"UNDO", "撤销"}, {"REDO", "重做"},
        {"MOVE", "移动"}, {"LOOK", "视角"}, {"ATTACK", "攻击"},
        {"RUN", "奔跑"}, {"SPRINT", "冲刺"}, {"AIM", "瞄准"},
        {"JUMP", "跳跃"}, {"CROUCH", "蹲下"}, {"DUCK", "蹲下"},
        {"COVER", "掩护"}, {"EXIT COVER", "离开"}, {"RELOAD", "换弹"},
        {"FIRE", "开火"}, {"FREE AIM", "自由瞄准"}, {"PUNCH", "出拳"},
        {"ALT", "变招"}, {"KICK", "踢击"}, {"BLOCK", "格挡"},
        {"PHONE", "手机"}, {"UP", "上"}, {"DOWN", "下"},
        {"LEFT", "左"}, {"RIGHT", "右"}, {"BACK", "返回"},
        {"SELECT", "确认"}, {"ACCEPT", "确认"}, {"CONFIRM", "确认"},
        {"CANCEL", "取消"}, {"PAUSE", "暂停"}, {"START", "开始"},
        {"VIEW", "查看"}, {"ACTION", "互动"}, {"ENTER", "上车"},
        {"EXIT", "下车"}, {"PICK UP", "拾取"}, {"PUT AWAY", "收起"},
        {"CAMERA", "视角"}, {"LOOK BACK", "回头"}, {"STEER", "转向"},
        {"THROTTLE", "油门"}, {"ACCELERATE", "油门"}, {"GAS", "油门"},
        {"BRAKE", "刹车"}, {"HANDBRAKE", "手刹"}, {"HANDBRK", "手刹"},
        {"HORN", "鸣笛"}, {"WEAPON / LIGHTS", "武器灯光"}, {"LIGHT", "车灯"},
        {"LIGHTS", "车灯"}, {"RADIO +", "下一台"}, {"RADIO -", "上一台"},
        {"NEXT RADIO", "下一台"}, {"PREV RADIO", "上一台"}, {"ASCEND", "上升"},
        {"DESCEND", "下降"}, {"YAW L", "左转"}, {"YAW R", "右转"},
        {"YAW LEFT", "左转"}, {"YAW RIGHT", "右转"}, {"DEPLOY", "开伞"},
        {"DETACH", "脱伞"}, {"SMOKE", "烟雾"}, {"L BRAKE", "左刹"},
        {"R BRAKE", "右刹"}, {"WEAPON", "武器"}, {"NEXT WEAPON", "下一把"},
        {"PREV WEAPON", "上一把"}, {"ZOOM +", "放大"}, {"ZOOM -", "缩小"},
        {"ZOOM IN", "放大"}, {"ZOOM OUT", "缩小"}, {"TARGET LEFT", "左目标"},
        {"TARGET RIGHT", "右目标"}, {"MOVE LEFT", "左移"}, {"MOVE RIGHT", "右移"},
        {"MOVE UP", "前进"}, {"MOVE DOWN", "后退"}, {"LOOK LEFT", "左看"},
        {"LOOK RIGHT", "右看"}, {"LOOK UP", "抬头"}, {"LOOK DOWN", "低头"},
        {"STEER LEFT", "左转"}, {"STEER RIGHT", "右转"}, {"VEHICLE UP", "前倾"},
        {"VEHICLE DOWN", "后仰"}, {"GUN LEFT", "左瞄"}, {"GUN RIGHT", "右瞄"},
        {"GUN UP", "上瞄"}, {"GUN DOWN", "下瞄"}, {"HOTWIRE LEFT", "左接线"},
        {"HOTWIRE RIGHT", "右接线"}, {"THROTTLE UP", "加速"}, {"THROTTLE DOWN", "减速"},
        {"RIGHT DOWN", "右杆下"}, {"RIGHT UP", "右杆上"}, {"RIGHT LEFT", "右杆左"},
        {"RIGHT RIGHT", "右杆右"}, {"HORIZONTAL", "横向"}, {"VERTICAL", "纵向"},
        {"RIGHT HORIZONTAL", "右杆横移"}, {"RIGHT VERTICAL", "右杆纵移"}, {"DONE", "完成"},
        {"RESET", "重置"}, {"SIZE -", "缩小"}, {"SIZE +", "放大"},
        {"OPACITY", "透明度"}, {"MIRROR", "镜像"}, {"STICK", "摇杆"},
        {"CAM SPEED", "视角速度"}, {"AIM SPEED", "瞄准速度"}, {"CAR CAM", "载具视角"},
        {"FLIGHT CAM", "飞行视角"}, {"INVERT Y", "反转纵轴"}, {"L BUMPER", "左肩键"},
        {"R BUMPER", "右肩键"}, {"L TRIGGER", "左扳机"}, {"R TRIGGER", "右扳机"},
        {"POSITION", "站位"}, {"READY", "准备"}, {"PULL / PUSH", "拉推"},
        {"REPOSITION", "换位"}, {"ADJUST ROLL", "调方向"}, {"SKIP SHOT", "跳过"},
        {"THROW", "投掷"}, {"STEADY", "稳住"}, {"FAST AIM", "快瞄"},
        {"SCORE", "得分"}, {"PLAY", "开始"}, {"ROTATE / DROP", "旋转落下"},
        {"ROTATE LEFT", "左旋"}, {"ROTATE RIGHT", "右旋"}, {"DROP", "落下"},
        {"POWER X", "能力X"}, {"POWER Y", "能力Y"}, {"POWER A", "能力A"},
        {"POWER B", "能力B"}, {"CONTINUE", "继续"}, {"INSTRUCTIONS", "说明"},
        {"EXIT TAXI", "下车"}, {"HURRY", "快点"}, {"DESTINATION", "目的地"},
        {"SKIP TRIP", "跳过"}, {"LEAVE", "离开"}, {"PLACE", "放置"},
        {"PLACE BALL", "摆球"}, {"AIM AGAIN", "重新瞄准"}, {"AIM CUE", "瞄准"},
        {"CUE TIP", "杆头"}, {"POWER SHOT", "强击"}, {"PRECISE", "微调"},
        {"MOVE MALLET", "移动球槌"}, {"SWING", "挥杆"}, {"DIRECTION", "方向"},
        {"BEAT", "节拍"}, {"DANCE", "跳舞"}, {"SWIPE L / R", "左右滑动"},
        {"OPPONENT A", "对手A"}, {"OPPONENT B", "对手B"}, {"OPPONENT X", "对手X"},
        {"CIRCLE TO DRINK", "画圈喝酒"}, {"DRINK", "喝酒"}, {"POP CORK", "开瓶"},
        {"SHAKE", "摇晃"}, {"SPRAY", "喷洒"}, {"HIGHER", "升高"},
        {"LOWER", "降低"}, {"FOCUS", "专注"}, {"DELETE", "删除"},
        {"UNARMED", "徒手"}, {"PISTOL", "手枪"}, {"DEAGLE", "沙鹰"},
        {"SHOTGUN", "霰弹枪"}, {"BARETTA", "霰弹枪"}, {"MICRO UZI", "乌兹"},
        {"MP5", "冲锋枪"}, {"AK47", "突击步枪"}, {"M4", "卡宾枪"},
        {"SNIPERRIFLE", "狙击枪"}, {"RIFLE", "步枪"}, {"RLAUNCHER", "火箭筒"},
        {"GRENADE", "手雷"}, {"MOLOTOV", "燃烧瓶"}, {"BASEBALLBAT", "棒球棍"},
        {"KNIFE", "小刀"},
    };

    private static native void nativeInstall(String[] keys, int[] pixels,
                                             int width, int height, int columns);

    static void install() {
        final int columns = 10, cellWidth = 96, cellHeight = 48;
        int width = columns * cellWidth;
        int height = ((LABELS.length + columns - 1) / columns) * cellHeight;
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
            paint.setColor(Color.WHITE);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextLocale(Locale.SIMPLIFIED_CHINESE);
            paint.setTextAlign(Paint.Align.CENTER);
            String[] keys = new String[LABELS.length];
            for (int i = 0; i < LABELS.length; i++) {
                // The native label includes at most 15 ASCII bytes and a terminator.
                String key = LABELS[i][0];
                keys[i] = key.substring(0, Math.min(15, key.length()));
                String label = LABELS[i][1];
                paint.setTextSize(35f);
                float measured = paint.measureText(label);
                if (measured > 80f) paint.setTextSize(35f * 80f / measured);
                float x = (i % columns + 0.5f) * cellWidth;
                float y = (i / columns + 0.5f) * cellHeight;
                canvas.drawText(label, x, y - (paint.ascent() + paint.descent()) * 0.5f, paint);
            }
            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            nativeInstall(keys, pixels, width, height, columns);
        } finally {
            bitmap.recycle();
        }
    }
}
