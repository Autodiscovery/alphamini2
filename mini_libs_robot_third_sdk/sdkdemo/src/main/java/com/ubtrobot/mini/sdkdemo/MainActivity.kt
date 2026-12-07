package com.ubtrobot.mini.sdkdemo

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.ubtech.logsdk.LogUtils
import com.ubtrobot.api.PirManager
import com.ubtrobot.api.PreProcessedRecorder
import com.ubtrobot.led.ColorUtil
import com.ubtrobot.led.LightApi
import com.ubtrobot.mini.sdkdemo.databinding.ActivityMainBinding
import com.ubtrobot.recorder.AudioRecordListener
import com.ubtrobot.recorder.AudioRecorder


class MainActivity : AppCompatActivity() {
    private val tag = "MainActivity"
    private lateinit var binding:ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
         binding = ActivityMainBinding.inflate(layoutInflater).apply {
             setContentView(root)
         }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }
    }




    fun initRecorder(view: View) {
        PreProcessedRecorder.init(this@MainActivity.applicationContext)
    }

    fun startRecorder(view: View) {
        if (!PreProcessedRecorder.start()) {
            Toast.makeText(this@MainActivity, "请初始化", Toast.LENGTH_SHORT).show()
        } else {
            PreProcessedRecorder.registerRecordListener (audioRecordListener,null, null, AudioRecorder.Type.FOR_WAKEUP)
            binding.tvRecordMsg.text = "开始录音"
            Toast.makeText(this@MainActivity, "开始录音", Toast.LENGTH_SHORT).show()
        }
    }

    fun stopRecorder(view: View) {
        PreProcessedRecorder.unregisterRecordListener(audioRecordListener, AudioRecorder.Type.FOR_WAKEUP)
        if (!PreProcessedRecorder.stop()) {
            Toast.makeText(this@MainActivity, "请初始化", Toast.LENGTH_SHORT).show()
        } else {
            binding.tvRecordMsg.text = "停止录音成功"
        }
    }

    private val audioRecordListener =
        AudioRecordListener { data, length ->
            binding.tvRecordMsg.text = "正在录音。。。data length===$length"
            LogUtils.d("MainActivity","正在录音。。。。")

        }



    fun openPir(view: View) {
        PirManager.openPir()
    }

    fun closePir(view: View) {
        PirManager.closePir()
    }

    fun registerPirEvent(view: View) {
        PirManager.subscribe(pirListener)
    }

    fun unRegisterPirEvent(view: View) {
        PirManager.unSubscribe(pirListener)
    }

    private val pirListener: (Int) -> Unit = { value ->
        //0表示没有识别到，1表示识别到
        binding.tvPirResultMsg.text = "pir value=======$value"
        Log.d(tag, "value=======$value")
    }

    fun isPirOpen(view: View) {
        binding.tvPirResultMsg.text = "isPirOpen=======${PirManager.isPirOpen()}"
        LogUtils.d("", "isPirOpen=======" + PirManager.isPirOpen())
    }



    fun ledNormal(view: View) {
        val list = listOf(0, 1, 2, 3,4,5,6,7)
        LightApi.getInstance().normalEffect(list, ColorUtil.rgbColor(30, 30, 30), 0, false)
    }

    fun ledGreen(view: View) {
        val list = listOf(0, 1, 2, 3,4,5,6,7)
        LightApi.getInstance().normalEffect(list,ColorUtil.rgbColor(0, 100, 0),0, false)
    }
    fun ledBlue(view: View) {
        val list = listOf(0, 1, 2, 3,4,5,6,7)
        LightApi.getInstance().normalEffect(list,ColorUtil.rgbColor(0, 0, 100),0, false)
    }
    fun ledRed(view: View) {
        val list = listOf(0, 1, 2, 3,4,5,6,7)
        LightApi.getInstance().normalEffect(list,ColorUtil.rgbColor(100, 0, 0),0, false)
    }

    fun ledBreath(view: View) {
        val list = listOf(0, 1, 2, 3)
        LightApi.getInstance().breathEffect(list, ColorUtil.rgbColor(20, 20, 20), 1600, 5000, false)
    }


    fun lightOff(view: View) {
         LightApi.getInstance().lightOffChest()
    }


    fun mouthOFF(view: View) {LightApi.getInstance().mouthOff()}

    fun mouthNormal(view: View) {
        LightApi.getInstance().mouthOn(127)
    }
    fun mouthBreathEffect(view: View) {LightApi.getInstance().mouthEffect(255,1000,1000,-1)}
    fun MouthMaximumBrightness(view: View) { LightApi.getInstance().mouthOn(255)}


    fun toExpressPage(view: View) { startActivity(Intent(this, ExpressActivity::class.java))}
    fun toActionControlPage(view: View) { startActivity(Intent(this, ActionActivity::class.java))}
    fun toBtnEventPage(view: View) { startActivity(Intent(this, BtnEventActivity::class.java))}
    fun toMotorControlPage(view: View) { startActivity(Intent(this, MotorActivity::class.java))}
    fun toRobotStatusPage(view: View) { startActivity(Intent(this, SysStatusActivity::class.java))}


}