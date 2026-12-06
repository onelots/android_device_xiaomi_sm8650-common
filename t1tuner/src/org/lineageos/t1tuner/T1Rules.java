/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.t1tuner;

import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.NodeList;

import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.xml.parsers.DocumentBuilderFactory;

/** NW-coexist rule engine of me_config.xml: radio states -> mode -> GPIO pattern. */
final class T1Rules {
    private static final int WILDCARD = 255;
    private static final int GPIO_COUNT = 4;

    private final List<Map<String, Integer>> mRules = new ArrayList<>();
    private final Map<Integer, String> mPatterns = new HashMap<>();

    T1Rules(InputStream in, String device, String hwc) throws Exception {
        NodeList configs = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(in).getElementsByTagName("deviceConfig");
        for (int i = 0; i < configs.getLength(); i++) {
            Element config = (Element) configs.item(i);
            Element hwcNode = (Element) config.getElementsByTagName("hwc").item(0);
            if (!device.equals(config.getAttribute("device_name")) || hwcNode == null
                    || !hwc.equals(hwcNode.getAttribute("hwc_name"))) {
                continue;
            }
            NodeList rules = config.getElementsByTagName("NWCoexistMapItem");
            for (int j = 0; j < rules.getLength(); j++) {
                NamedNodeMap attrs = rules.item(j).getAttributes();
                Map<String, Integer> rule = new HashMap<>();
                for (int k = 0; k < attrs.getLength(); k++) {
                    rule.put(attrs.item(k).getNodeName(),
                            Integer.parseInt(attrs.item(k).getNodeValue().trim()));
                }
                mRules.add(rule);
            }
            NodeList modes = config.getElementsByTagName("NWCoexistControlMapItem");
            for (int j = 0; j < modes.getLength(); j++) {
                Element mode = (Element) modes.item(j);
                StringBuilder pattern = new StringBuilder();
                for (int k = 0; k < GPIO_COUNT; k++) {
                    String v = mode.getAttribute("outGPIO" + k).trim();
                    // Anything but '0'/'1' makes the driver leave that GPIO untouched
                    pattern.append(v.equals("0") || v.equals("1") ? v : "/");
                }
                mPatterns.put(Integer.parseInt(mode.getAttribute("mode").trim()),
                        pattern.toString());
            }
            return;
        }
    }

    /** GPIO pattern of a mode, null if the config does not define it. */
    String pattern(int mode) {
        return mPatterns.get(mode);
    }

    /** Mode of the first rule whose dimensions are all wildcard or equal to the state. */
    int mode(Map<String, Integer> state) {
        for (Map<String, Integer> rule : mRules) {
            boolean match = true;
            for (Map.Entry<String, Integer> dim : rule.entrySet()) {
                int want = dim.getValue();
                if (!dim.getKey().equals("outMode") && want != WILDCARD
                        && want != state.getOrDefault(dim.getKey(), 0)) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return rule.getOrDefault("outMode", -1);
            }
        }
        return -1;
    }

    /** Self-check against the stock file: java -ea T1Rules.java me_config.xml */
    public static void main(String[] args) throws Exception {
        T1Rules gl = new T1Rules(new FileInputStream(args[0]), "aurora", "GL");
        assert "1001".equals(gl.pattern(gl.mode(Map.of())));
        assert "0000".equals(gl.pattern(gl.mode(Map.of("ntn", 1, "wifi", 1))));
        assert 3 == gl.mode(Map.of("bt", 1, "bt1", 1, "voice", 2, "weak1", 1));
        assert "1011".equals(gl.pattern(3));
        assert "1001".equals(gl.pattern(gl.mode(Map.of("voice", 1, "weak1", 1, "wifi", 1))));
        assert "1111".equals(gl.pattern(gl.mode(Map.of("bt", 1, "bt1", 1, "voice", 1))));
        assert "1111".equals(gl.pattern(gl.mode(Map.of("hotspot", 1))));
        assert "1001".equals(gl.pattern(gl.mode(Map.of("bt", 1, "weak1", 1))));
        T1Rules cn = new T1Rules(new FileInputStream(args[0]), "aurora", "CN");
        assert "0101".equals(cn.pattern(cn.mode(Map.of("ntn", 1, "tchipDefault", 1))));
        assert new T1Rules(new FileInputStream(args[0]), "aurora", "XX").mode(Map.of()) == -1;
        System.out.println("ok");
    }
}
