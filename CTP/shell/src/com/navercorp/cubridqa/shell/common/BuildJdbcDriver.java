/**
 * Copyright (c) 2016, Search Solution Corporation. All rights reserved.
 *
 * <p>Redistribution and use in source and binary forms, with or without modification, are permitted
 * provided that the following conditions are met:
 *
 * <p>* Redistributions of source code must retain the above copyright notice, this list of
 * conditions and the following disclaimer.
 *
 * <p>* Redistributions in binary form must reproduce the above copyright notice, this list of
 * conditions and the following disclaimer in the documentation and/or other materials provided with
 * the distribution.
 *
 * <p>* Neither the name of the copyright holder nor the names of its contributors may be used to
 * endorse or promote products derived from this software without specific prior written permission.
 *
 * <p>THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
 * IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
 * FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
 * CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY,
 * WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY
 * WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package com.navercorp.cubridqa.shell.common;

import com.navercorp.cubridqa.common.SFTP;
import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * JDBC driver of the build under test, for ha_repl and cdc_repl. The build may refuse CTP's bundled
 * driver (PROTOCOL_V13), so its own driver is loaded from a test host in an isolated class loader.
 */
public class BuildJdbcDriver {

    // Shared by all envs of one task: this class is loaded by the task's class loader (the
    // ha_repl/cdc_repl jar's Class-Path), not by the CTP JVM's, and a task tests one build.
    private static volatile Driver driver;
    private static File driverJar;
    private static final AtomicInteger attempts = new AtomicInteger();
    private static final ReentrantLock fetchLock = new ReentrantLock();
    private static final int FETCH_WAIT_SECONDS = 60;

    public static Connection connect(SSHConnect ssh, String url, String user, String password)
            throws SQLException {
        Driver d = get(ssh);
        if (d != null) {
            Properties props = new Properties();
            props.put("user", user);
            props.put("password", password);
            try {
                return d.connect(url, props);
            } catch (LinkageError e) {
                // A class of the build's jar can fail to link only on first use: drop the driver so
                // the next connection fetches again, and use the bundled one for this connection.
                synchronized (BuildJdbcDriver.class) {
                    if (driver == d) {
                        driver = null;
                        driverJar.delete();
                    }
                }
                System.out.println("Use CTP's bundled JDBC driver (build driver failed): " + e);
            }
        }
        return DriverManager.getConnection(url, user, password);
    }

    // One env fetches while the others wait; a stalled fetch holds them up for at most
    // FETCH_WAIT_SECONDS, after which they fetch their own. Null keeps the bundled driver.
    private static Driver get(SSHConnect ssh) {
        boolean locked = false;
        try {
            for (int i = 0; i < FETCH_WAIT_SECONDS && !locked; i++) {
                if (driver != null || ssh == null) {
                    return driver;
                }
                locked = fetchLock.tryLock(1, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return driver;
        }
        try {
            if (driver == null) {
                fetch(ssh);
            }
            return driver;
        } finally {
            if (locked) fetchLock.unlock();
        }
    }

    private static void fetch(SSHConnect ssh) {
        int attempt = attempts.incrementAndGet();
        String source = "attempt " + attempt + " on " + ssh;
        File localJar = null;
        SFTP sftp = null;
        try {
            String remoteJar =
                    ssh.execute(new GeneralScriptInput("echo $CUBRID/jdbc/cubrid_jdbc.jar")).trim();
            source = remoteJar + ", " + source;
            localJar = File.createTempFile("cubrid_jdbc_", ".jar");
            localJar.deleteOnExit();
            sftp = ssh.createSFTP();
            sftp.download(remoteJar, localJar.getAbsolutePath());
        } catch (Exception e) {
            if (localJar != null) localJar.delete();
            System.out.println("Use CTP's bundled JDBC driver (" + source + "): " + e);
            return;
        } finally {
            if (sftp != null) sftp.close();
        }
        publish(localJar, source);
    }

    // Loads the jar unless another env has already published a driver (first wins).
    private static synchronized void publish(File jar, String source) {
        if (driver != null) {
            jar.delete();
            return;
        }
        try {
            ClassLoader platform = ClassLoader.getSystemClassLoader().getParent();
            URLClassLoader loader = new URLClassLoader(new URL[] {jar.toURI().toURL()}, platform);
            driver =
                    (Driver)
                            Class.forName("cubrid.jdbc.driver.CUBRIDDriver", true, loader)
                                    .newInstance();
            driverJar = jar;
            System.out.println("JDBC driver of the build under test: " + source);
        } catch (Exception | LinkageError e) {
            jar.delete();
            System.out.println("Use CTP's bundled JDBC driver (" + source + "): " + e);
        }
    }
}
