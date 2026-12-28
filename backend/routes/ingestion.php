<?php

use App\Http\Controllers\HttpSourceController;
use App\Http\Controllers\MobileDeviceController;
use App\Http\Controllers\NativeDeviceController;
use App\Http\Controllers\NativeReadingExportController;
use App\Http\Controllers\NativeWorkspaceController;
use App\Http\Middleware\AuthenticateHttpSource;
use App\Http\Middleware\AuthenticateNativeDevice;
use App\Http\Middleware\PreventAuthCaching;
use Illuminate\Support\Facades\Route;

Route::post('ingestion/http/{source}', [HttpSourceController::class, 'ingest'])
    ->whereUuid('source')
    ->middleware([PreventAuthCaching::class, 'throttle:http-ingestion-ip', AuthenticateHttpSource::class]);

Route::prefix('native')->middleware(PreventAuthCaching::class)->group(function () {
    Route::post('login', [NativeDeviceController::class, 'login'])->middleware('throttle:30,1,post-auth-login:');
    Route::post('redeem', [NativeDeviceController::class, 'redeem'])->middleware('throttle:10,1,native-redeem:');

    Route::middleware(AuthenticateNativeDevice::class)->group(function () {
        Route::delete('session', [NativeDeviceController::class, 'logout'])->middleware('throttle:20,1,native-logout:');
        Route::post('workspace', NativeWorkspaceController::class)->middleware('throttle:90,1,native-workspace:');
        Route::post('record-photos', [NativeWorkspaceController::class, 'uploadRecordPhoto'])->middleware('throttle:20,1,native-record-photos:');
        Route::post('reading-exports', NativeReadingExportController::class)->middleware('throttle:10,1,sensor-report-export:');
        Route::post('first-site', [MobileDeviceController::class, 'createFirstSite'])->middleware('throttle:10,1,native-first-site:');
        Route::post('journal-notes/batch', [MobileDeviceController::class, 'importJournal'])->middleware('throttle:12,1,native-journal-import:');
        Route::get('journal-notes', [MobileDeviceController::class, 'transferJournal'])->middleware('throttle:60,1,native-journal-copy:');
        Route::post('offline-plants/import', [MobileDeviceController::class, 'importPlant'])->middleware('throttle:20,1,native-plant-import:');
        Route::get('offline-plants/{plant}/history', [MobileDeviceController::class, 'plantHistory'])->whereUuid('plant')->middleware('throttle:60,1,native-plant-history:');
        Route::get('offline-stock', [MobileDeviceController::class, 'offlineStock'])->middleware('throttle:60,1,native-stock-list:');
        Route::post('offline-stock/items', [MobileDeviceController::class, 'importStockItem'])->middleware('throttle:20,1,native-stock-items:');
        Route::get('offline-stock/{balance}/ledger', [MobileDeviceController::class, 'stockLedger'])->whereUuid('balance')->middleware('throttle:30,1,native-stock-ledger:');
        Route::post('offline-stock/{balance}/ledger', [MobileDeviceController::class, 'importStockLedger'])->whereUuid('balance')->middleware('throttle:10,1,native-stock-import:');
        Route::post('offline-stock/{item}', [MobileDeviceController::class, 'uploadStock'])->whereUuid('item')->middleware('throttle:30,1,native-stock-move:');
        require __DIR__.'/mobile-sync.php';
    });
});
