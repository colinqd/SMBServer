import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Environment
import android.os.IBinder
import android.text.format.Formatter
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.File

class SMBService : Service() {
    private lateinit var smbClient: SMBClient
    private var connection: Connection? = null
    private var session: Session? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        smbClient = SMBClient()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startSMBServer()
        return START_STICKY
    }

    private fun startSMBServer() {
        try {
            // 获取设备IP地址
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ipAddress = Formatter.formatIpAddress(wifiManager.connectionInfo.ipAddress)

            // 建立连接和会话
            connection = smbClient.connect(ipAddress)
            val authContext = AuthenticationContext("username", "password".toCharArray(), "domain")
            session = connection?.authenticate(authContext)

            // 创建共享（这里可以扩展为多个共享）
            val sharePath = getExternalStoragePath() // 获取外置存储路径
            createShare("AndroidShare", sharePath, session)

        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun createShare(shareName: String, sharePath: String, session: Session?) {
        try {
            // 在实际实现中，这里需要调用SMB库的API来创建共享
            // 以下为概念性代码
            val share = session?.connectShare(shareName)
            if (share is DiskShare) {
                // 设置共享权限
                setSharePermissions(share, shareName)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun setSharePermissions(share: DiskShare, shareName: String) {
        // 设置读写权限（实际实现需要调用SMB库的权限API）
        // 这里可以添加用户权限管理逻辑
    }

    private fun getExternalStoragePath(): String {
        // 获取外置存储器路径（USB、SD卡等）
        val externalDirs = ContextWrapper(applicationContext).externalMediaDirs
        return if (externalDirs.size > 1) {
            externalDirs[1].absolutePath // 通常第一个是内置，第二个是外置
        } else {
            Environment.getExternalStorageDirectory().absolutePath
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        session?.close()
        connection?.close()
        smbClient.close()
    }
}