package com.dafeiyu

/**
 * 三角洲专用模型（Dawan_0121_v11s_320_float32.tflite）的 7 类输出定义：
 *   0 = body        敌人身体
 *   1 = head        敌人头部
 *   2 = friendly    友方（默认排除）
 *   3 = item        物资（默认排除）
 *   4 = infrared    红外标记（默认排除）
 *   5 = range_body  远距敌人身体
 *   6 = range_head  远距敌人头部
 */
object DeltaClasses {
    const val BODY = 0
    const val HEAD = 1
    const val FRIENDLY = 2
    const val ITEM = 3
    const val INFRARED = 4
    const val RANGE_BODY = 5
    const val RANGE_HEAD = 6
    const val COUNT = 7

    private val NAMES = arrayOf("body", "head", "friendly", "item", "infrared", "range_body", "range_head")

    /** 每类在 HUD 与主页卡片上的配色（ARGB） */
    private val COLORS = intArrayOf(
        0xFF6EE7B7.toInt(), // body        薄荷青
        0xFFFF7A5C.toInt(), // head        亮红橙
        0xFF5EE1FF.toInt(), // friendly    冰蓝
        0xFFFFCC44.toInt(), // item        琥珀
        0xFFC084FC.toInt(), // infrared    淡紫
        0xFF34D399.toInt(), // range_body  翠绿
        0xFFFB7185.toInt()  // range_head  玫红
    )

    /** 默认可锁类别：body/head/range_body/range_head */
    const val DEFAULT_MASK =
        (1 shl BODY) or (1 shl HEAD) or (1 shl RANGE_BODY) or (1 shl RANGE_HEAD)

    fun name(cls: Int): String = if (cls in NAMES.indices) NAMES[cls] else "cls$cls"
    fun color(cls: Int): Int = if (cls in COLORS.indices) COLORS[cls] else 0xFF6EE7B7.toInt()

    /** 依据 AimConfig.enemyMask 判断该类是否允许锁定 */
    fun isEnemy(cls: Int): Boolean = cls in 0 until COUNT && (AimConfig.enemyMask and (1 shl cls)) != 0

    /** 模型已直接给出头部框时配合使用 boxAimRatio / aimOffsetYRatio */
    fun isHead(cls: Int): Boolean = cls == HEAD || cls == RANGE_HEAD
}
