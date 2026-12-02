package dev.capturekit.segment

import dev.capturekit.capture.LabelMap

/** COCO category ids (the 91-id numbering with gaps) as RF-DETR outputs them: display words and core object classes. */
object CocoLabels {
    private val names = mapOf(
        1 to "person", 2 to "bicycle", 3 to "car", 4 to "motorcycle", 5 to "airplane", 6 to "bus", 7 to "train", 8 to "truck", 9 to "boat",
        10 to "traffic light", 11 to "fire hydrant", 13 to "stop sign", 14 to "parking meter", 15 to "bench", 16 to "bird", 17 to "cat",
        18 to "dog", 19 to "horse", 20 to "sheep", 21 to "cow", 22 to "elephant", 23 to "bear", 24 to "zebra", 25 to "giraffe",
        27 to "backpack", 28 to "umbrella", 31 to "handbag", 32 to "tie", 33 to "suitcase", 34 to "frisbee", 35 to "skis", 36 to "snowboard",
        37 to "ball", 38 to "kite", 39 to "baseball bat", 40 to "baseball glove", 41 to "skateboard", 42 to "surfboard", 43 to "racket",
        44 to "bottle", 46 to "glass", 47 to "cup", 48 to "fork", 49 to "knife", 50 to "spoon", 51 to "bowl", 52 to "banana", 53 to "apple",
        54 to "sandwich", 55 to "orange", 56 to "broccoli", 57 to "carrot", 58 to "hot dog", 59 to "pizza", 60 to "donut", 61 to "cake",
        62 to "chair", 63 to "sofa", 64 to "plant", 65 to "bed", 67 to "table", 70 to "toilet", 72 to "TV", 73 to "laptop", 74 to "mouse",
        75 to "remote", 76 to "keyboard", 77 to "phone", 78 to "microwave", 79 to "oven", 80 to "toaster", 81 to "sink", 82 to "fridge",
        84 to "book", 85 to "clock", 86 to "vase", 87 to "scissors", 88 to "teddy bear", 89 to "hair dryer", 90 to "toothbrush",
    )

    /** True for ids the model was trained on (the numbering has gaps the model can still fire on). */
    fun known(cocoId: Int): Boolean = cocoId in names

    fun name(cocoId: Int): String = names[cocoId] ?: "object"

    /** Core object class ([LabelMap]) of a COCO id, or [LabelMap.UNKNOWN]. LabelMap uses the 0-based detector index. */
    fun coreClass(cocoId: Int): Int = LabelMap.coreClass(cocoId - 1)
}
