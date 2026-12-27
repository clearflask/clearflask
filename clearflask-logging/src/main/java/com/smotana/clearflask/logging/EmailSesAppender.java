// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.logging;

import ch.qos.logback.classic.net.SMTPAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.helpers.CyclicBuffer;
import ch.qos.logback.core.pattern.PatternLayoutBase;
import ch.qos.logback.core.util.ContentTypeUtil;
import com.amazonaws.services.simpleemail.AmazonSimpleEmailServiceClient;
import com.amazonaws.services.simpleemail.model.RawMessage;
import com.amazonaws.services.simpleemail.model.SendRawEmailRequest;

import javax.mail.Message.RecipientType;
import javax.mail.Multipart;
import javax.mail.internet.*;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.*;

public class EmailSesAppender extends SMTPAppender {
    public static final String CONFIG_AWS_SES_LOGBACK_CREDS = "awsSesLogback";
    private static final InternetAddress[] EMPTY_IA_ARRAY = new InternetAddress[0];
    private static final String charsetEncoding = "UTF-8";
    private static final Properties defaultProperties = new Properties();
    /** Well below the 10MB limit of the service, encoding makes it larger */
    private static final int MAX_EVENTS_LENGTH = 2_000_000;
    private AmazonSimpleEmailServiceClient ses;

    InternetAddress getAddress(String addressStr) {
        try {
            return new InternetAddress(addressStr);
        } catch (AddressException e) {
            addError("Could not parse address [" + addressStr + "].", e);
            return null;
        }
    }

    private List<InternetAddress> parseAddress(ILoggingEvent event) {
        int len = getToList().size();

        List<InternetAddress> iaList = new ArrayList<InternetAddress>();

        for (int i = 0; i < len; i++) {
            try {
                PatternLayoutBase<ILoggingEvent> emailPL = getToList().get(i);
                String emailAdrr = emailPL.doLayout(event);
                if (emailAdrr == null || emailAdrr.length() == 0) {
                    continue;
                }
                InternetAddress[] tmp = InternetAddress.parse(emailAdrr, true);
                iaList.addAll(Arrays.asList(tmp));
            } catch (AddressException e) {
                addError("Could not parse email address for [" + getToList().get(i) + "] for event [" + event + "]", e);
                return iaList;
            }
        }

        return iaList;
    }

    @Override
    protected void sendBuffer(CyclicBuffer<ILoggingEvent> cb, ILoggingEvent lastEventObject) {
        // Note: this code already owns the monitor for this
        // appender. This frees us from needing to synchronize on 'cb'.
        int eventCount = cb.length();
        StringBuffer events = new StringBuffer();
        fillBuffer(cb, events);
        // The events are gone from the buffer by now
        if (!send(events, lastEventObject)) {
            send(new StringBuffer("<tr><td>")
                    .append(eventCount)
                    .append(" log events could not be sent, see the log file</td></tr>"), lastEventObject);
        }
    }

    /** Keeps the most recent events if there are too many to send. */
    @Override
    protected void fillBuffer(CyclicBuffer<ILoggingEvent> cb, StringBuffer sbuf) {
        Deque<String> events = new ArrayDeque<>();
        int eventsLength = 0;
        int omitted = 0;
        int len = cb.length();
        for (int i = 0; i < len; i++) {
            String event = layout.doLayout(cb.get());
            events.addLast(event);
            eventsLength += event.length();
            while (eventsLength > MAX_EVENTS_LENGTH) {
                eventsLength -= events.removeFirst().length();
                omitted++;
            }
        }
        if (omitted > 0) {
            sbuf.append("<tr><td>").append(omitted).append(" log events were omitted, see the log file</td></tr>");
        }
        events.forEach(sbuf::append);
    }

    protected void sendRaw(byte[] mail) {
        if (ses == null) {
            synchronized (this) {
                if (ses == null) {
                    ses = new AmazonSimpleEmailServiceClient();
                }
            }
        }
        ses.sendRawEmail(new SendRawEmailRequest().withRawMessage(new RawMessage().withData(ByteBuffer.wrap(mail))));
    }

    /** @return False if sending failed */
    private boolean send(StringBuffer events, ILoggingEvent lastEventObject) {
        try {
            MimeBodyPart part = new MimeBodyPart();

            StringBuffer sbuf = new StringBuffer();

            String header = layout.getFileHeader();
            if (header != null) {
                sbuf.append(header);
            }
            String presentationHeader = layout.getPresentationHeader();
            if (presentationHeader != null) {
                sbuf.append(presentationHeader);
            }
            sbuf.append(events);
            String presentationFooter = layout.getPresentationFooter();
            if (presentationFooter != null) {
                sbuf.append(presentationFooter);
            }
            String footer = layout.getFileFooter();
            if (footer != null) {
                sbuf.append(footer);
            }

            String subjectStr = "Undefined subject";
            if (subjectLayout != null) {
                subjectStr = subjectLayout.doLayout(lastEventObject);

                // The subject must not contain new-line characters, which cause
                // an SMTP error (LOGBACK-865). Truncate the string at the first
                // new-line character.
                int newLinePos = (subjectStr != null) ? subjectStr.indexOf('\n') : -1;
                if (newLinePos > -1) {
                    subjectStr = subjectStr.substring(0, newLinePos);
                }
            }

            MimeMessage mimeMsg = new MimeMessage(session);

            if (getFrom() != null) {
                mimeMsg.setFrom(getAddress(getFrom()));
            } else {
                mimeMsg.setFrom();
            }

            mimeMsg.setSubject(subjectStr, charsetEncoding);

            List<InternetAddress> destinationAddresses = parseAddress(lastEventObject);
            if (destinationAddresses.isEmpty()) {
                addInfo("Empty destination address. Aborting email transmission");
                return true;
            }

            InternetAddress[] toAddressArray = destinationAddresses.toArray(EMPTY_IA_ARRAY);
            mimeMsg.setRecipients(RecipientType.TO, toAddressArray);

            String contentType = layout.getContentType();

            if (ContentTypeUtil.isTextual(contentType)) {
                part.setText(sbuf.toString(), charsetEncoding, ContentTypeUtil.getSubType(contentType));
            } else {
                part.setContent(sbuf.toString(), layout.getContentType());
            }

            Multipart mp = new MimeMultipart();
            mp.addBodyPart(part);
            mimeMsg.setContent(mp);

            mimeMsg.setSentDate(new Date());
            addInfo("About to send out SMTP message \"" + subjectStr + "\" to " + Arrays.toString(toAddressArray));

            try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                mimeMsg.writeTo(out);
                sendRaw(out.toString().getBytes("UTF-8"));
            }
            return true;
        } catch (Exception e) {
            System.err.println("Error occurred while sending e-mail notification.");
            e.printStackTrace();
            addError("Error occurred while sending e-mail notification.", e);
            return false;
        }
    }
}
