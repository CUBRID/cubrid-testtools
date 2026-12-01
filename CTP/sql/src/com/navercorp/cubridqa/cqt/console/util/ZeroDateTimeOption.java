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
package com.navercorp.cubridqa.cqt.console.util;

/**
 * APIS-1143: connect with zeroDateTimeBehavior=convertToString when the driver has it, so a zero
 * date (0000-00-00) prints as it is, as csql and CCI print it, instead of Error:-21027.
 *
 * <p>A driver without the value refuses it at connect ("invalid URL"), and CTP runs every branch
 * with the JDBC driver of the build under test, so the option is set only for a driver that
 * defines it: cubrid.jdbc.jci.UConnection.ZERO_DATETIME_BEHAVIOR_CONVERT_TO_STRING. A URL that
 * already names zeroDateTimeBehavior is left as it is.
 */
public final class ZeroDateTimeOption {
    static final String NAME = "zeroDateTimeBehavior";
    static final String VALUE = "convertToString";

    private ZeroDateTimeOption() {}

    public static String apply(String url, ClassLoader driverLoader) {
        if (url == null || url.indexOf(NAME + "=") >= 0 || !supported(driverLoader)) {
            return url;
        }
        return url + (url.indexOf('?') >= 0 ? "&" : "?") + NAME + "=" + VALUE;
    }

    static boolean supported(ClassLoader driverLoader) {
        try {
            Class<?> c = Class.forName("cubrid.jdbc.jci.UConnection", false, driverLoader);
            return VALUE.equals(c.getField("ZERO_DATETIME_BEHAVIOR_CONVERT_TO_STRING").get(null));
        } catch (Throwable t) {
            return false;
        }
    }
}
