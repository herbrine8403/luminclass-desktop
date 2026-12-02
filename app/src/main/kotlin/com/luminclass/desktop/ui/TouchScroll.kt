package com.luminclass.desktop.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput

/**
 * 让滚轮之外的「手指拖拽」也能滚动。
 *
 * Compose Desktop 的滚动容器只认鼠标滚轮：触摸屏上一根手指按住往上推，
 * 页面纹丝不动。教室大屏就是触摸屏，老师想翻课表、翻转写全文时，
 * 唯一的办法是去找屏幕边缘那根细滚动条——按不准、还容易被当成拖窗口。
 *
 * 这里不重造滚动，只是把手指的纵向位移换算成滚动量交给容器自己处理，
 * 所以惯性、边界回弹、懒加载复用全都还是原来的行为。
 */
fun Modifier.touchScroll(state: ScrollState): Modifier = this.pointerInput(state) {
    detectVerticalDragGestures { change, dragAmount ->
        // 先认领事件，否则横向滑动手势会同时被父级的窗口拖动吃掉
        change.consume()
        // 手指往下拉（dragAmount > 0）是「看上面」，滚动量要减
        state.dispatchRawDelta(-dragAmount)
    }
}

fun Modifier.touchScroll(state: LazyListState): Modifier = this.pointerInput(state) {
    detectVerticalDragGestures { change, dragAmount ->
        change.consume()
        state.dispatchRawDelta(-dragAmount)
    }
}
