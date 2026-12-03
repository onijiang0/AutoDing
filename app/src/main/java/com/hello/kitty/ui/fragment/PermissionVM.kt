package com.hello.kitty.ui.fragment

import androidx.databinding.ObservableBoolean
import com.hello.kitty.base.BaseViewModel

class PermissionVM : BaseViewModel() {
    val accessibilityEnable = ObservableBoolean()
    val bgStartEnable = ObservableBoolean()

}