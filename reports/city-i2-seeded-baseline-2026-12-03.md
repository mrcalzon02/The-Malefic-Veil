# I2 seeded City A baseline, December 3, 2026

Normal frontage assembly passed for 20 distinct seeds on Windows Java 17.0.12 with
a 256 MB heap cap. Java 26 produced an identical log. Each seed was regenerated independently and matched
its first fingerprint. The fingerprint includes collision tiles, roads, plot
templates, entrances, upper rooms, stairs and ordinary host prop placements.
The test created no screenshots.

```text
java -Xmx256m -Djava.awt.headless=true -cp build/city-i2-java17-classes veil.SeededCityBaselineTest
PASS SEEDED_CITY_BASELINE seeds=20 rooms=2552 decks=27608 stairs=1047 roundTrips=40 hostSteps=10740
```

The test checks roof and floor meshes in the actual loaded scene. Every
fitted stair has an unobstructed shaft, a supported upper landing and a trace
up and down the traversal solver. On each map, a walker enters one safe lot
and one resource lot from the facing street, reaches the upper room, steps
off the landing, then returns to the same street. These movements use the
game host's movement path with generated props and vehicles in their initial
positions.

The existing CityFloorInteractionTest, CityLayoutTest and WorldSelfTest also
passed. This is the CPU seeded acceptance slice. It does not certify an
installed-client tour, authored-scene publication, vehicle travel or two-client
stair behavior.

| Seed | Rooms | Deck bays | Stairs | Host moves | Fingerprint |
| --: | --: | --: | --: | --: | --- |
| 20261020 | 128 | 1256 | 52 | 680 | `9704b779f5938dbd66104c5688b1112574c9f3bdd069758416daf616cf8b2c48` |
| 42 | 122 | 1348 | 50 | 452 | `98ad4b3a9ed12db466efa84c85892f47030a7082137493b81faff139e0cdfa6c` |
| 0 | 146 | 1588 | 68 | 636 | `c6d08b9ed7f63420d5195ea202c9e3b83c7536d70ea2079d3975368adaf1979c` |
| 1 | 120 | 1322 | 50 | 524 | `789571f4ff8d2579241f0b0103d7dd03a9babaa63128a2773a6b213e510c5fd9` |
| -1 | 141 | 1466 | 55 | 452 | `994c02732814f63bc977fc147b3a186bbce9eeee9adf7cee76491205e88ea03d` |
| 567 | 127 | 1362 | 49 | 292 | `d71b9c624c8c40fe8b9951266db46f0892b60b6d0038c6dc125ff975e093a348` |
| 887766 | 115 | 1252 | 47 | 452 | `d04afcd4d868a3282d69917dfdd1c3644b1fd1c107b0b00e49f0988e11c10aaa` |
| 57113 | 124 | 1266 | 51 | 612 | `89a87bd2571adfb72cfdee0fccffe5aa4264e070e6ddcede4c11fc78eb47922c` |
| -73 | 126 | 1310 | 50 | 384 | `facbe2e169dc307e22efa9459cc4c67115356a7e3911ea5cbd452196d8ca1ecb` |
| 11407 | 129 | 1506 | 54 | 448 | `a32b0c0c8e08410a45c334900d22e3b549dc6356a5da4c94a9a77a87f3a23e55` |
| 20261130 | 117 | 1310 | 51 | 640 | `fa9fffa32802520b4840c3f47e2b81e623dc22092f5d6f9cab5804c2c2b6985e` |
| 20261203 | 132 | 1562 | 54 | 556 | `c8f09ed26cc1736c9af1990958b22cf717ae29622d10a0e52c989aa017fce4a2` |
| 3398012 | 131 | 1394 | 54 | 660 | `65d6873c4cd37f86786c6133bcdcb76acb376b6e348d08517b5e3920982771e2` |
| -4801983 | 132 | 1376 | 54 | 560 | `e72c92b01faa29da1334991ca8b87103f9f25140c6973b4f81063d53e12536b8` |
| 1234567891011 | 124 | 1248 | 47 | 732 | `3888324eb6fee99963177cde5ef74bc699ac2a0724a7112da4f949bc3bb45f47` |
| 2235460336590304 | 128 | 1398 | 52 | 604 | `ca3ddc9043b17a6c3b039e228c71ed6de48915a6fe78bf3ef868fc9f0868ab7c` |
| -223649097310 | 122 | 1464 | 50 | 464 | `f37483ef90971ca54f2f47574c3ecd2321ae9724f37cc4ea14335273ca5d10d0` |
| -9223372036854775691 | 141 | 1634 | 65 | 684 | `8f8df7f5fcd213fbf813ce22d00f228e377fe63eb0ced14c8d4e927d86861ee6` |
| 9223372036854774895 | 120 | 1296 | 44 | 428 | `54bd93c256e31a688e3d5892f36dc76d87ac8b05c427c9f84a16a6990a57019f` |
| 8675309 | 127 | 1250 | 50 | 480 | `5bc18f3b28f28c6b0c81f9461fb00194ee0d252f618648132a6220ceb06600a2` |
