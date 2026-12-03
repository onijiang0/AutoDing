package com.hello.kitty.net.api

import com.hello.kitty.base.ApiResponse
import com.hello.kitty.bean.Version
import retrofit2.http.GET

interface UpdateApi {
    @GET("api/version.json")
    suspend fun getVersion(): ApiResponse<Version>
}