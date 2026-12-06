package com.hello.kitty.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Log
import android.view.MenuItem
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.viewpager2.widget.ViewPager2
import com.afollestad.materialdialogs.MaterialDialog
import com.blankj.utilcode.util.CacheDiskUtils
import com.blankj.utilcode.util.ImageUtils
import com.blankj.utilcode.util.IntentUtils
import com.blankj.utilcode.util.LogUtils
import com.blankj.utilcode.util.ScreenUtils
import com.blankj.utilcode.util.TimeUtils
import com.gyf.immersionbar.ImmersionBar
import com.hello.kitty.AndroidxBaseActivity
import com.hello.kitty.R
import com.hello.kitty.actions.DingSignAction
import com.hello.kitty.adapter.FragAdapter
import com.hello.kitty.databinding.ActivityMainBinding
import com.hello.kitty.ui.fragment.AutoDingDingFragment
import com.hello.kitty.ui.fragment.SettingsFragment
import com.hello.kitty.utils.Constant
import com.hello.kitty.utils.StatusBarColorUtil
import com.hello.kitty.utils.Utils
import com.hello.kitty.utils.launchWithExpHandler
import com.hello.kitty.utils.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AndroidxBaseActivity<ActivityMainBinding?>() {
    private var menuItem: MenuItem? = null
    private var actionJob: Job? = null
    private val fragmentList: MutableList<Fragment> = ArrayList()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        this.window.addFlags(
            WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
    }

    override fun setupTopBarLayout() {
        ImmersionBar.with(this)
            .fitsSystemWindows(true)
            .statusBarColor(R.color.scheduleBackground)
            .statusBarDarkFont(true)
            .navigationBarColor(R.color.white)
            .navigationBarDarkIcon(true)
            .init()
        viewBinding!!.titleView.visibility = android.view.View.GONE
    }

    override fun initData() {
        fragmentList.add(AutoDingDingFragment())
        fragmentList.add(SettingsFragment())
    }

    public override fun initEvent() {
        viewBinding!!.bottomNavigation.setOnItemSelectedListener { item: MenuItem ->
            val itemId = item.itemId
            if (itemId == R.id.nav_auto_sign) {
                viewBinding!!.mViewPager.currentItem = 0
            } else if (itemId == R.id.nav_settings) {
                viewBinding!!.mViewPager.currentItem = 1
            }
            false
        }
        val fragmentAdapter = FragAdapter(this, fragmentList)
        viewBinding!!.mViewPager.adapter = fragmentAdapter
        viewBinding!!.mViewPager.offscreenPageLimit = fragmentList.size
        viewBinding!!.mViewPager.registerOnPageChangeCallback(object :
            ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (menuItem != null) {
                    menuItem!!.isChecked = false
                } else {
                    viewBinding!!.bottomNavigation.menu.getItem(0).isChecked = false
                }
                menuItem = viewBinding!!.bottomNavigation.menu.getItem(position)
                menuItem!!.isChecked = true
                viewBinding!!.titleView.visibility = android.view.View.GONE
            }
        })
        if (!Utils.isAppAvailable(Constant.DINGDING)) {
            MaterialDialog(this).show {
                title(text = "温馨提醒")
                message(text = "手机没有安装钉钉软件，无法自动打卡")
                positiveButton(text = "退出") {
                    finish()
                }
            }
        }
    }

    @Deprecated("Deprecated in Java", ReplaceWith("moveTaskToBack(false)"))
    override fun onBackPressed() {
        moveTaskToBack(false)
    }

    companion object {
        const val EXTRA_ACTION = "action"

    }
}