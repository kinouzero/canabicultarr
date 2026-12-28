<?php

use App\Http\Controllers\MobileDeviceController;
use Illuminate\Support\Facades\Route;

Route::get('offline-files', [MobileDeviceController::class, 'offlineFiles'])->middleware('throttle:60,1,mobile-files-list:');
Route::post('offline-files/selection', [MobileDeviceController::class, 'offlineFileSelection'])->middleware('throttle:60,1,mobile-files-selection:');
Route::get('offline-files/{file}', [MobileDeviceController::class, 'downloadOfflineFile'])->whereUuid('file')->middleware('throttle:30,1,mobile-files-download:');
Route::get('offline-sites', [MobileDeviceController::class, 'offlineSites'])->middleware('throttle:30,1,mobile-devices-offline:');
Route::get('offline-journal', [MobileDeviceController::class, 'offlineJournal'])->middleware('throttle:60,1,mobile-journal-download:');
Route::get('offline-plants', [MobileDeviceController::class, 'offlinePlants'])->middleware('throttle:30,1,mobile-plants-download:');
Route::post('offline-attachments/{plant}', [MobileDeviceController::class, 'uploadAttachment'])->whereUuid('plant')->middleware('throttle:20,1,mobile-attachments-upload:');
Route::post('offline-maintenance/{plant}', [MobileDeviceController::class, 'uploadMaintenance'])->whereUuid('plant')->middleware('throttle:30,1,mobile-maintenance-upload:');
Route::post('offline-watering/{plant}', [MobileDeviceController::class, 'uploadWatering'])->whereUuid('plant')->middleware('throttle:30,1,mobile-watering-upload:');
Route::post('offline-plants', [MobileDeviceController::class, 'uploadPlannedPlant'])->middleware('throttle:30,1,mobile-plants-upload:');
Route::post('journal-notes', [MobileDeviceController::class, 'uploadJournalNote'])->middleware('throttle:30,1,mobile-journal-upload:');
