/*
 * Copyright (C) 2026 Velocity Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.velocitypowered.proxy.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Locale;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.translation.TranslationStore;
import org.junit.jupiter.api.Test;

class ClosestLocaleTranslatorTest {

  private static final Locale EN_US = Locale.US;
  private static final Locale EN_PT = Locale.forLanguageTag("en-PT");
  private static final Locale EN_GB = Locale.UK;
  private static final Locale EN_AU = Locale.forLanguageTag("en-AU");

  @Test
  void exactLocalesMatchThemselvesWhenUsRegisteredFirst() {
    ClosestLocaleTranslator translator = translator();
    translator.registerKnown(EN_US);
    translator.registerKnown(EN_PT);

    assertEquals(EN_US, translator.lookupClosest(EN_US));
    assertEquals(EN_PT, translator.lookupClosest(EN_PT));
  }

  @Test
  void exactLocalesMatchThemselvesWhenPirateRegisteredFirst() {
    ClosestLocaleTranslator translator = translator();
    translator.registerKnown(EN_PT);
    translator.registerKnown(EN_US);

    assertEquals(EN_US, translator.lookupClosest(EN_US));
    assertEquals(EN_PT, translator.lookupClosest(EN_PT));
  }

  @Test
  void unknownVariantFallsBackToSameLanguage() {
    ClosestLocaleTranslator translator = translator();
    translator.registerKnown(EN_US);
    translator.registerKnown(Locale.GERMANY);

    assertEquals(EN_US, translator.lookupClosest(EN_GB));
    assertEquals(EN_US, translator.lookupClosest(EN_AU));
    assertEquals(Locale.GERMANY, translator.lookupClosest(Locale.forLanguageTag("de-AT")));
  }

  @Test
  void unknownLanguageReturnsRequestedLocale() {
    ClosestLocaleTranslator translator = translator();
    translator.registerKnown(EN_US);

    assertEquals(Locale.FRANCE, translator.lookupClosest(Locale.FRANCE));
  }

  @Test
  void chineseVariantsDoNotFallBackToEachOther() {
    ClosestLocaleTranslator translator = translator();
    translator.registerKnown(Locale.SIMPLIFIED_CHINESE);
    translator.registerKnown(Locale.TRADITIONAL_CHINESE);

    assertEquals(Locale.SIMPLIFIED_CHINESE, translator.lookupClosest(Locale.SIMPLIFIED_CHINESE));
    assertEquals(Locale.TRADITIONAL_CHINESE, translator.lookupClosest(Locale.TRADITIONAL_CHINESE));
    Locale hongKong = Locale.forLanguageTag("zh-HK");
    assertEquals(hongKong, translator.lookupClosest(hongKong));
  }

  @Test
  void lateRegistrationUpdatesPreviousLookups() {
    ClosestLocaleTranslator translator = translator();
    assertEquals(EN_GB, translator.lookupClosest(EN_GB));

    translator.registerKnown(EN_US);
    assertEquals(EN_US, translator.lookupClosest(EN_GB));
    assertEquals(EN_US, translator.lookupClosest(EN_PT));

    translator.registerKnown(EN_PT);
    assertEquals(EN_PT, translator.lookupClosest(EN_PT));
    assertEquals(EN_US, translator.lookupClosest(EN_US));
  }

  private static ClosestLocaleTranslator translator() {
    return new ClosestLocaleTranslator(TranslationStore.messageFormat(Key.key("velocity", "test")));
  }
}
