package dev.jpm.license;

import dev.jpm.api.json.Jsonc;
import dev.jpm.testing.Checkout;
import dev.jpm.util.Fs;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LicensesTest {
    @Test
    void readsExpressions() {
        assertEquals(List.of("MIT", "Apache-2.0"), Licenses.ids("MIT OR Apache-2.0"));
        assertEquals(
                List.of("GPL-2.0-only"),
                Licenses.ids("GPL-2.0-only WITH Classpath-exception-2.0"),
                "an exception is not a license"
        );
        assertEquals(List.of("MIT"), Licenses.ids("(MIT AND LicenseRef-mine)"));
        assertEquals(List.of(), Licenses.unknown("MIT OR Apache-2.0"));
        assertEquals(List.of("Apach-2.0"), Licenses.unknown("MIT OR Apach-2.0"));
        assertEquals("Apache-2.0", Licenses.find("apache-2.0").id(), "SPDX ids match ignoring case");
    }

    @Test
    void suggestsTheIdMeant() {
        assertEquals("Apache-2.0", Licenses.suggest("Apach-2.0"));
        assertEquals("GPL-3.0-only", Licenses.suggest("GPL-3.0"));
        assertEquals("MIT", Licenses.suggest("MTI"));
        assertNull(Licenses.suggest("completely-made-up-license"));
    }

    @Test
    void findsTheIdOfAPomLicense() {
        assertEquals("Apache-2.0", Licenses.forNameOrUrl("The Apache Software License, Version 2.0", null));
        assertEquals("Apache-2.0", Licenses.forNameOrUrl("Apache License, Version 2.0", null));
        assertEquals("MIT", Licenses.forNameOrUrl("MIT License", null));
        assertEquals("MIT", Licenses.forNameOrUrl("MIT", null));
        assertEquals("Apache-2.0", Licenses.forNameOrUrl("ASL", "https://www.apache.org/licenses/LICENSE-2.0.txt"));
        assertNull(Licenses.forNameOrUrl("Our own license", "https://example.com/license"));
    }

    @Test
    void recognisesLicenseTexts() {
        assertEquals(
                List.of("MIT"),
                Licenses.detect(
                        "MIT License\n\nCopyright (c) 2026 Ann\n\nPermission is hereby granted, free of charge, to any "
                                + "person"
                                + " ...\n\nThe above copyright notice and this permission\n notice shall be included "
                                + "in all copies."
                )
        );
        assertEquals(
                "Apache-2.0",
                Licenses.detect(
                        "                                 Apache License\n                           Version 2.0, "
                                + "January 2004"
                )
                        .getFirst()
        );
        assertEquals(
                "GPL-3.0-or-later",
                Licenses.detect("GNU GENERAL PUBLIC LICENSE\nVersion 3, 29 June 2007").getFirst()
        );
        assertEquals(
                "LGPL-2.1-or-later",
                Licenses.detect("GNU LESSER GENERAL PUBLIC LICENSE\nVersion 2.1, February 1999").getFirst()
        );
        assertEquals(
                "BSD-2-Clause",
                Licenses.detect("Redistribution and use in source and binary forms, with or without modification")
                        .getFirst()
        );
        assertEquals(
                "BSD-3-Clause",
                Licenses.detect("Redistribution and use in source and binary forms ... 3. Neither the name of")
                        .getFirst()
        );
        assertEquals(List.of(), Licenses.detect("All rights reserved."));
        assertTrue(
                Licenses.names("GPL-3.0-only", Licenses.detect("GNU GENERAL PUBLIC LICENSE Version 3, 29 June 2007"))
        );
        assertTrue(Licenses.names("MIT OR Apache-2.0", List.of("MIT")));
        assertFalse(Licenses.names("Apache-2.0", List.of("MIT")));
    }

    @Test
    void aLicenseNamedLaterInTheTextIsNotItsLicense() {
        assertEquals(
                "GPL-3.0-or-later",
                Licenses.detect("GNU GENERAL PUBLIC LICENSE\nVersion 3, 29 June 2007\n"
                        + "13. Use with the GNU Affero General Public License.\nunder version 3 of the GNU Affero "
                        + "General Public License\n"
                        + "use the GNU Lesser General\nPublic License instead of this License.")
                        .getFirst()
        );
        assertEquals(
                "AGPL-3.0-or-later",
                Licenses.detect("GNU AFFERO GENERAL PUBLIC LICENSE\nVersion 3, 19 November 2007\n"
                        + "13. Remote Network Interaction; Use with the GNU General Public License.\nversion 3 of the "
                        + "GNU General Public License")
                        .getFirst()
        );
        assertEquals(
                "LGPL-3.0-or-later",
                Licenses.detect("GNU LESSER GENERAL PUBLIC LICENSE\nVersion 3, 29 June 2007\n"
                        + "incorporates the terms and conditions of version 3 of the GNU General Public License")
                        .getFirst()
        );
        assertEquals(
                "GPL-2.0-or-later",
                Licenses.detect("GNU GENERAL PUBLIC LICENSE\nVersion 2, June 1991\n"
                        + "covered by the GNU Lesser General Public License instead")
                        .getFirst()
        );
    }

    @Test
    void fillsInTheYearAndTheHolder() {
        assertEquals(
                "Copyright (c) 2026 Ann Smith\n",
                Licenses.fill("Copyright (c) <year> <copyright holders>", 2026, "Ann Smith")
        );
        assertEquals("Copyright 2026 Ann\n", Licenses.fill("Copyright [yyyy] [name of copyright owner]", 2026, "Ann"));
        assertEquals(
                "Copyright (c) 2026 <copyright holders>\n",
                Licenses.fill("Copyright (c) <year> <copyright holders>", 2026, null)
        );
    }

    @Test
    void findsThePlaceholdersLeft() {
        assertEquals(
                List.of(new Licenses.Placeholder("<year>", 3), new Licenses.Placeholder("<copyright holders>", 3)),
                Licenses.placeholders("MIT License\n\nCopyright (c) <year> <copyright holders>\n\n<year>")
        );
        for (String p : List.of(
                "{year}",
                "{project}",
                "{name of author}",
                "{fullname}",
                "[fullname]",
                "[yyyy]",
                "{{ organization }}",
                "${licensor name}",
                "<Owner Organization Name>",
                "[SOFTWARE NAME]",
                "<COPYRIGHT HOLDER>",
                "[xxxx]"
        ))
            assertEquals(
                    List.of(p),
                    Licenses.placeholders("Copyright " + p + " and others")
                            .stream()
                            .map(Licenses.Placeholder::text)
                            .toList()
            );
        for (String p : List.of(
                "<https://fsf.org/>",
                "<ann@example.org>",
                "[1]",
                "[the two-clause BSD license]",
                "[Project name](https://example.org)",
                "[required/not required]",
                "(year)",
                "[Software]"
        ))
            assertEquals(List.of(), Licenses.placeholders("Copyright " + p + " and others"), p);
    }

    @Test
    void placeholdersOfTheOfficialTextStay() {
        assertEquals(
                List.of(),
                Licenses.placeholders(
                        "Apache License\n END OF TERMS AND CONDITIONS\n APPENDIX: How to apply the Apache License to "
                                + "your work.\n"
                                + " Copyright [yyyy] [name of copyright owner]"
                )
        );
        assertEquals(
                List.of(),
                Licenses.placeholders("GNU GENERAL PUBLIC LICENSE\n How to Apply These Terms to Your New Programs\n"
                        + " Copyright (C) <year>  <name of author>\n <program>  Copyright (C) <year>  <name of "
                        + "author>")
        );
        assertEquals(
                List.of(),
                Licenses.placeholders(
                        "Educational Community License\n include this notice:\n Copyright (c) <year> <copyright "
                                + "holders>"
                )
        );
        assertEquals(
                List.of("{fullname}"),
                Licenses.placeholders(
                        "Copyright {fullname}\n\nGNU GENERAL PUBLIC LICENSE\n How to Apply These Terms\n <year>"
                )
                        .stream()
                        .map(Licenses.Placeholder::text)
                        .toList(),
                "a notice above the terms is the project's"
        );
    }

    @Test
    void knowsWhichPlaceholdersItFills() {
        assertTrue(Licenses.fills(new Licenses.Placeholder("<year>", 1)));
        assertTrue(Licenses.fills(new Licenses.Placeholder("<copyright holders>", 1)));
        assertFalse(Licenses.fills(new Licenses.Placeholder("[SOFTWARE NAME]", 1)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theSchemaListsEveryCurrentId() {
        Map<String, Object> schema = (Map<String, Object>) Jsonc.parse(
                Fs.read(Checkout.root().resolve("cli/src/assets/dev/jpm/project.schema.json"))
        );
        Map<String, Object> license =
                (Map<String, Object>) ((Map<String, Object>) schema.get("properties")).get("license");
        List<Object> enumIds =
                (List<Object>) ((Map<String, Object>) ((List<Object>) license.get("anyOf")).getFirst()).get("enum");
        List<String> current = Licenses.all().values().stream()
                .filter(l -> !l.deprecated())
                .map(Licenses.License::id)
                .toList();
        assertEquals(
                current,
                enumIds,
                "run python3 schema/spdx.py to bring the schema and spdx-licenses.json back in step"
        );
        assertTrue(Licenses.listVersion().matches("\\d+\\.\\d+(\\.\\d+)?"));
    }
}
