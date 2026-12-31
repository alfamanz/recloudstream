// Use an integer for version numbers
version = 1

cloudstream {
    description = "Provider film & series Sub Indo: Layarkaca21, CGVINDO, BioskopKeren, iQ.com, Dutamovie21, Indomax21, Pusatfilm21"
    authors = listOf("alfamanz")

    /**
    * Status int as one of the following:
    * 0: Down
    * 1: Ok
    * 2: Slow
    * 3: Beta-only
    **/
    status = 1

    tvTypes = listOf("Movie", "TvSeries", "Anime")

    requiresResources = true
    language = "id"

    iconUrl = "https://raw.githubusercontent.com/alfamanz/recloudstream/master/SubIndo/icon.png"
}
