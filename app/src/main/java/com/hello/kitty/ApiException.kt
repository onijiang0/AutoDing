package com.hello.kitty

class ApiException(val errorMessage: String, val errorCode: Int) :
    Throwable()