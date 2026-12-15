/*
 * Copyright (C) 2018-2026 Velocity Contributors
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

import java.text.MessageFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.translation.Translator;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

/**
 * Matches a player's locale to the "closest" Velocity locale, for message localization.
 */
public class ClosestLocaleTranslator implements Translator {

  private final Translator delegate;
  private final Set<Locale> known;
  private final Map<String, Locale> byLanguage;

  /**
   * Creates a translator that asks the delegate in the closest known locale.
   *
   * @param delegate translator holding the messages
   */
  public ClosestLocaleTranslator(Translator delegate) {
    this.delegate = delegate;
    this.known = ConcurrentHashMap.newKeySet();
    this.byLanguage = new ConcurrentHashMap<>();
  }

  /**
   * Registers a known locale.
   *
   * @param locale locale to register
   */
  public void registerKnown(Locale locale) {
    this.known.add(locale);
    if (locale.getLanguage().equals(Locale.CHINESE.getLanguage())) {
      return;
    }

    this.byLanguage.put(locale.getLanguage(), locale);
  }

  @Override
  public @NotNull Key name() {
    return delegate.name();
  }

  @Override
  public boolean canTranslate(@NotNull String key, @NotNull Locale locale) {
    return delegate.canTranslate(key, lookupClosest(locale));
  }

  @Override
  public @Nullable MessageFormat translate(@NotNull String key, @NotNull Locale locale) {
    return delegate.translate(key, lookupClosest(locale));
  }

  @Override
  public @Nullable Component translate(@NotNull TranslatableComponent component,
                                       @NotNull Locale locale) {
    return delegate.translate(component, lookupClosest(locale));
  }

  /**
   * Finds the closest known locale.
   *
   * @param locale locale to look up
   * @return closest known locale
   */
  @VisibleForTesting
  Locale lookupClosest(Locale locale) {
    if (this.known.contains(locale)) {
      return locale;
    }
    return this.byLanguage.getOrDefault(locale.getLanguage(), locale);
  }
}
