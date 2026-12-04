
package com.intercom.app

/* Настройки, которые интерфейс меняет через мост, а сервис читает */
object AirConfig {
    @Volatile var airOn: Boolean = false
    @Volatile var delaySec: Int = 3          // 0..10 секунд тишины до возврата музыки
    @Volatile var sensitivity: Int = 4       // 1..10
    @Volatile var speechVolume: Int = 80     // 0..100, только громкость речи
    @Volatile var wantDiscovery: Boolean = false
    @Volatile var bridge: Boolean = true     // мост связи: ретрансляция через соседние устройства
    @Volatile var sleepOnCall: Boolean = true // засыпать во время телефонных звонков
    @Volatile var deviceName: String = ""    // имя этого устройства; пусто — модель телефона
}
