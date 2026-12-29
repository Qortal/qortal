package org.qortal.test;

import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

public class QAppsTimeoutTests {

    private static final long MINUTE = 60 * 1000L;

    /** Actions that the UI only carries out, or answers, once the user has approved them. */
    private static final List<String> ACTIONS_NEEDING_APPROVAL = List.of(
            "ADD_FOREIGN_SERVER", "ADD_GROUP_ADMIN", "ADD_LIST_ITEMS", "ADMIN_ACTION", "BAN_FROM_GROUP", "BUY_NAME",
            "CANCEL_GROUP_BAN", "CANCEL_GROUP_INVITE", "CANCEL_SELL_NAME", "CANCEL_TRADE_SELL_ORDER", "CREATE_GROUP",
            "CREATE_POLL", "CREATE_TRADE_BUY_ORDER", "CREATE_TRADE_SELL_ORDER", "DELETE_HOSTED_DATA", "DELETE_LIST_ITEM",
            "DEPLOY_AT", "GET_HOSTED_DATA", "GET_LIST_ITEMS", "GET_USER_ACCOUNT", "GET_USER_WALLET", "GET_USER_WALLET_INFO",
            "GET_USER_WALLET_TRANSACTIONS", "INVITE_TO_GROUP", "JOIN_GROUP", "KICK_FROM_GROUP", "LEAVE_GROUP", "LOCK_TAB",
            "MULTI_ASSET_PAYMENT_WITH_PRIVATE_DATA", "NOTIFICATION_PERMISSION", "PUBLISH_MULTIPLE_QDN_RESOURCES", "PUBLISH_QDN_RESOURCE",
            "REENCRYPT_GROUP_KEYS", "REGISTER_NAME", "REMOVE_FOREIGN_SERVER", "REMOVE_GROUP_ADMIN", "SAVE_FILE", "SELL_NAME",
            "SEND_CHAT_MESSAGE", "SEND_COIN", "SESSION_PERMISSIONS", "SET_CURRENT_FOREIGN_SERVER", "SIGN_FOREIGN_FEES",
            "SIGN_TRANSACTION", "TRANSFER_ASSET", "UPDATE_FOREIGN_FEE", "UPDATE_GROUP", "UPDATE_NAME", "VOTE_ON_POLL");

    @Test
    public void testActionsNeedingApprovalAllowTimeForTheUser() throws IOException {
        Map<String, Long> timeouts = readDefaultTimeouts();

        List<String> tooShort = new ArrayList<>();
        for (String action : ACTIONS_NEEDING_APPROVAL) {
            if (timeouts.getOrDefault(action, 0L) < 5 * MINUTE) {
                tooShort.add(action);
            }
        }

        assertTrue("Default timeout too short for: " + tooShort, tooShort.isEmpty());
    }

    /** Reads the timeout of each action listed in getDefaultTimeout() in q-apps.js, when shown in the UI. */
    private static Map<String, Long> readDefaultTimeouts() throws IOException {
        String script;
        try (InputStream inputStream = QAppsTimeoutTests.class.getClassLoader().getResourceAsStream("q-apps/q-apps.js")) {
            assertNotNull(inputStream);
            script = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        }

        int start = script.indexOf("function getDefaultTimeout(action)");
        int end = script.indexOf("default:", start);
        assertTrue(start >= 0 && end > start);

        Map<String, Long> timeouts = new HashMap<>();
        List<String> actions = new ArrayList<>();
        Matcher matcher = Pattern.compile("case \"(\\w+)\":|return ([\\d* ]+);").matcher(script.substring(start, end));
        while (matcher.find()) {
            if (matcher.group(1) != null) {
                actions.add(matcher.group(1));
                continue;
            }

            long timeout = 1;
            for (String factor : matcher.group(2).split("\\*")) {
                timeout *= Long.parseLong(factor.trim());
            }
            for (String action : actions) {
                assertNull("Listed twice: " + action, timeouts.put(action, timeout));
            }
            actions.clear();
        }
        return timeouts;
    }

}
