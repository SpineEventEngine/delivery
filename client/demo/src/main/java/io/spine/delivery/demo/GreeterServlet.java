/*
 * Copyright 2026 CodeMatters, Lda.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under
 * the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 */

package io.spine.delivery.demo;

import com.google.common.base.Strings;
import com.google.common.net.MediaType;
import io.spine.delivery.demo.command.SayHello;
import io.spine.delivery.demo.event.SaidHello;

import javax.servlet.annotation.WebServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.spine.util.Exceptions.newIllegalStateException;
import static java.lang.String.format;
import static javax.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static javax.servlet.http.HttpServletResponse.SC_OK;

/**
 * Provides a GET HTTP request handler greets the caller.
 *
 * <p>The caller can only be greeted once. For all the subsequent calls returns an error.
 */
@SuppressWarnings("serial")
@WebServlet(name = "Greeter", value = "/greet")
public final class GreeterServlet extends ContextAwareServlet {

    @Override
    @SuppressWarnings("UnstableApiUsage" /* `MediaType` is available for around 10 years now. */)
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        logger().atDebug().log(() -> "Handling a greeting.");
        var personName = req.getParameter("name");
        if (Strings.isNullOrEmpty(personName)) {
            logger().atInfo().log(() -> "No person name specified.");
            resp.sendError(
                    SC_BAD_REQUEST,
                    "The person name must be specified in the `name` parameter."
            );
            return;
        }
        logger().atInfo().log(() -> format("Greeting person `%s`.", personName));
        var sayHello = SayHello.newBuilder()
                .setName(personName)
                .build();
        var greeted = new CountDownLatch(1);
        var startTime = System.currentTimeMillis();
        var subscription = spineClient
                .asGuest()
                .command(sayHello)
                .observe(SaidHello.class, e -> {
                    var endTime = System.currentTimeMillis();
                    var greeting = e.getGreeting();
                    logger().atInfo().log(() -> format(
                            "Said `%s` to `%s` in %d ms.",
                            greeting, personName, (endTime - startTime)));
                    try {
                        resp.setContentType(MediaType.PLAIN_TEXT_UTF_8.type());
                        resp.getWriter()
                            .println(greeting);
                        resp.setStatus(SC_OK);
                    } catch (IOException ex) {
                        throw newIllegalStateException(
                                ex, "Unable to write response to the caller."
                        );
                    } finally {
                        greeted.countDown();
                    }
                })
                .onServerError((msg, error) -> {
                    logger().atTrace().log(() -> format(
                            "Server was not able to handle the command `%s`: %s",
                            msg.getClass(), error));
                    greeted.countDown();
                })
                .post();
        try {
            logger().atDebug().log(() -> "Waiting for the command to pass through.");
            greeted.await(30, TimeUnit.SECONDS);
            logger().atTrace().log(() -> format(
                    "Greeted latch count is %d.", greeted.getCount()));
        } catch (InterruptedException e) {
            throw newIllegalStateException(e, "Hanged while waiting for a greeting :-(");
        }
        // The subscription is `null` if the server refused it or the command.
        if (subscription != null) {
            logger().atDebug().log(() -> "Unsubscribing from updates.");
            spineClient.subscriptions()
                       .cancel(subscription);
        }
    }
}
