# Composable image loading

```kotlin
import com.mcal.assets.AssetSource
import com.mcal.image.ui.AsyncImage
import com.mcal.ui.Modifier
import com.mcal.ui.Text
import com.mcal.ui.runtime.Composable
import com.mcal.ui.unit.dp

@Composable
fun Avatar(source: AssetSource) {
    AsyncImage(source, Modifier.size(48.dp), contentDescription = "Avatar",
        loading = { Text("Loading") }, error = { Text("Image unavailable") })
}
```

This ordinary function has no UI receiver, backend key or platform adapter. Each compiler composition
call group supplies identity; application list keys use the SDK composition/lazy APIs. Loading/error
slots are composable; network/decoder work remains owned by the window's `ImageUiOwner`. Existing
policy, playback, lifecycle visibility, pixel budget and joined cleanup behavior are unchanged.
Network caching still requires an explicit credential partition for the default CacheFirst policy.
Corner radius is `Dp`; skeleton configuration retains its existing SDK data type.

The receiver-based overload is SDK SPI requiring `InternalUiApi` opt-in. Composable image tests use
controlled common image backends, not native decoder or OS integration claims.
