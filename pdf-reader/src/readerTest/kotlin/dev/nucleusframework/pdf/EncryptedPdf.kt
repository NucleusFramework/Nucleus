package dev.nucleusframework.pdf

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * A one-page 200 x 200 pt PDF filled with pure blue, encrypted by Core Graphics with the
 * standard security handler (V4 / R4, AES-128): user password [PASSWORD], owner "owner".
 */
internal object EncryptedPdf {
    const val PASSWORD: String = "nucleus-secret"

    @OptIn(ExperimentalEncodingApi::class)
    val bytes: ByteArray by lazy {
        Base64.decode(
            "JVBERi0xLjYKJcTl8uXrp/Og0MTGCjQgMCBvYmoKPDwgL0xlbmd0aCA2NCAvRmlsdGVyIC9GbGF0ZURlY29kZSA+PgpzdHJlYW0K" +
                "pVmjy+1pZj4iTDnon1UnU2qLTO0WHjBgCNh+JzFzwvkIpAdAlau1AoH8KjG/Sf/mHyNT6qtm4/Ezj89ytJ8I8wplbmRzdHJlYW0K" +
                "ZW5kb2JqCjEgMCBvYmoKPDwgL1R5cGUgL1BhZ2UgL1BhcmVudCAyIDAgUiAvUmVzb3VyY2VzIDMgMCBSIC9Db250ZW50cyA0IDAg" +
                "UiA+PgplbmRvYmoKMyAwIG9iago8PCAvUHJvY1NldCBbIC9QREYgXSAvQ29sb3JTcGFjZSA8PCAvQ3MxIDUgMCBSID4+ID4+CmVu" +
                "ZG9iago2IDAgb2JqCjw8IC9OIDMgL0FsdGVybmF0ZSAvRGV2aWNlUkdCIC9MZW5ndGggMTEwNCAvRmlsdGVyIC9GbGF0ZURlY29k" +
                "ZSA+PgpzdHJlYW0KBJydvJbKOCtFkaXbGox8XvocLZ74UYVNVE2AjkYOZi5Dc/4j9nymy46xtpyZkxGd14CwpWA2m8rJJVkm0BMV" +
                "BjCW/nU/0olgWM70ZxcWJbLUjNR426Q+a6V2jTm+FXvxC1q4Oexc5Udpbh+vjrPK9oCCCAk1WWcRuHQkkN8uknfnDTQFWq+BrB4+" +
                "Adk6Ea6rTbvSUZPjy1KJALz1C/7VfMRSRplvZEJLVScbNHIHDvJPYQQonskowiGjFUBZP4owujlQZ5O8SGkyGqJcexD0eFvV2noc" +
                "g6SqkbLDXIwj8HocIC60UVqHoQlzQmieUCGK8LXbAzZxrasVeWP2CZPYnhPFQWKGSXXHOd7d6DiG94Da2i5tX+QiaLjd0XO4RiDH" +
                "5QzKZKbYKnZz+1NSr4Qyn0Y0Ze6J3IDOAFGHF20jpWovq181EkwLfRqYK8sMXR0s1PcMLNjWX6D0wBMg8Dxc5GoSIS6vOUBGQWXO" +
                "6zAQ+wk9N8H78sDgpEksTEaacC5vcBnaJPTRwMKaI2rgAJQlCaDYHFQuQDxG+Tmw5IA8iOf+Wwv69nNpVMrVmPMcS3hUnnT96BfI" +
                "e+bPX6m/vsy/46MC8B0RgXDuXJq87HWD40srAiROS25sLeoGwSUHd3FE8N0X3fW9fMunrhesEk6KRChwzyGA4eE0OULshTEs/Ivw" +
                "YWSZxX104ekTyO2MD/Mj6neom7VXjPTREWgTPKK7Mf5JTijbjLVg6rjyr31w4Mf8VEjMEznb1VJd42CikWty4lmaWXmyVGvCC3oR" +
                "i4sK6gsxs3Ks9lOqRP/T3gXd7kAmCZ7Tye9p6zykxZbxCh905o3rQdfBNXgR6NNAiXJI9wBczZ74Nwcvg5QFcasgJ/DbG+d+8+Yr" +
                "RxEBKcZA+mXc3M8nftk7g4Vv8rQLJsfVmI1eszR4zaHLXQv0NKdBF/4182PJ1yErpmM6H5LeCXo8/FMJfYGRhTmhpvfSaDZsb5Kj" +
                "jGfIvl7JG8fowHywHK8HacTkJhKUpJZhCN0DyYg24pnKVyZ/6CgnbA+vUEk2SkDv7xYHXq3mOuOPSDWC+hdnQ7yPavwZrpagW2ph" +
                "V0KB8xE7Pyza3y5IT5Pb2DAFxh9mG8u8JoH9F8sDfE0RyIRdAGKZZyStcytoc340H5RZdFz7IR/dJMwbr6XL3wrgNvjx2rtxJ5Fw" +
                "LzCUMljFgGBGJJZvkls5ZGj6BT1tnuOKhtS0HDMatMGR84GV8ci/Nzoy72nyKzC3XngkGV6g/ARIhQ14zN/V91HRxZeTTxE3J4dh" +
                "VWU1GphX2h3EX5gPdmm2f7HgY9Q4VnBcMV0Ly8soCWmsyyZcu1fVQUdtp/BhjLkGzv55/KS89URHprQZB7KXR//QyvI7ZAuyaRYB" +
                "fUJdbpSZqQP5qES8WslZQTLGJg06WkH+e4VDY8/XuHvreJeQXs+Wao6/C88D72KWLtcni58o2q1+wbMbzYd6n9LxCmVuZHN0cmVh" +
                "bQplbmRvYmoKNSAwIG9iagpbIC9JQ0NCYXNlZCA2IDAgUiBdCmVuZG9iagoyIDAgb2JqCjw8IC9UeXBlIC9QYWdlcyAvTWVkaWFC" +
                "b3ggWzAgMCAyMDAgMjAwXSAvQ291bnQgMSAvS2lkcyBbIDEgMCBSIF0gPj4KZW5kb2JqCjcgMCBvYmoKPDwgL1R5cGUgL0NhdGFs" +
                "b2cgL1BhZ2VzIDIgMCBSIC9WZXJzaW9uIC8xLjYgPj4KZW5kb2JqCjggMCBvYmoKPDwgL1Byb2R1Y2VyICjLXDAyNVwwMDVSl2rt" +
                "pd9cMDAznpJ6I8+Vq7/sXDAxNV06iV1fXDAxNuvcdmq6yvMzV3g0QFwwMTYuU+k+XDAyMlwwMjCeKi0m1FwwMTJcMDM1Z0Hzmnhc" +
                "MDAwPFvH8uphNXL6vONcMDAxVuxcMDAyXDAxMYHdXDAzNjsquykKL0NyZWF0aW9uRGF0ZSAoyf1BXDAzN53P3FaQS9BgXDAyMUmy" +
                "yTq841wwMzQ0fYhcMDI0eDSG+e6JpsNcMDM0OC5YXDAxM+6ZbFe7XDAyMLu5T2kvKQovTW9kRGF0ZSAoP4whb1KM8U9jmSXG9TyW" +
                "XDAxMvZSudelrbxedi1cMDIx4Zx1XDAzNGBSnLotYPWdzrCFqlwwMjJcMDIx+8UlKQo+PgplbmRvYmoKOSAwIG9iago8PCAvRmls" +
                "dGVyIC9TdGFuZGFyZCAvViA0IC9SIDQgL0xlbmd0aCAxMjggL0NGIDw8IC9TdGRDRiA8PCAvQXV0aEV2ZW50IC9Eb2NPcGVuCi9D" +
                "Rk0gL0FFU1YyIC9MZW5ndGggMTYgPj4gPj4gL1N0bUYgL1N0ZENGIC9TdHJGIC9TdGRDRiAvRW5jcnlwdE1ldGFkYXRhIHRydWUK" +
                "L08gPDEwYTU4NTQxYzUzMzNlZmJkYTVlYmQ2YjQwNTFhOGZkOWE0NDkxNTk2MmRmYjdjMWQ4ZGViNGMyYmY3MWUxYTE+IC9VIDw4" +
                "NzNiYmMxNjYwNzczNTc0MGJjZmExNWE1YWI2ZTM1MTAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwPgovUCAtNCA+Pgpl" +
                "bmRvYmoKeHJlZgowIDEwCjAwMDAwMDAwMDAgNjU1MzUgZiAKMDAwMDAwMDE1NyAwMDAwMCBuIAowMDAwMDAxNTQ0IDAwMDAwIG4g" +
                "CjAwMDAwMDAyMzcgMDAwMDAgbiAKMDAwMDAwMDAyMiAwMDAwMCBuIAowMDAwMDAxNTA5IDAwMDAwIG4gCjAwMDAwMDAzMDUgMDAw" +
                "MDAgbiAKMDAwMDAwMTYyNyAwMDAwMCBuIAowMDAwMDAxNjkwIDAwMDAwIG4gCjAwMDAwMDIwMTAgMDAwMDAgbiAKdHJhaWxlcgo8" +
                "PCAvU2l6ZSAxMCAvUm9vdCA3IDAgUiAvRW5jcnlwdCA5IDAgUiAvSW5mbyA4IDAgUiAvSUQgWyA8OTc1MjFiMmM3ZmZhNjc3YWFi" +
                "NjI5ZWZlZjI2NWU0Y2M+Cjw5NzUyMWIyYzdmZmE2NzdhYWI2MjllZmVmMjY1ZTRjYz4gXSA+PgpzdGFydHhyZWYKMjMzMQolJUVP" +
                "Rgo=",
        )
    }
}
